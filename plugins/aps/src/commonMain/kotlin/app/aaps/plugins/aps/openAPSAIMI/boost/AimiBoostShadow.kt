package app.aaps.plugins.aps.openAPSAIMI.boost

import app.aaps.core.data.aps.SMBDefaults
import app.aaps.core.data.model.BS
import app.aaps.core.data.model.RM
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.GlucoseStatus
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.RT
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.DoubleKey
import app.aaps.core.keys.IntKey
import app.aaps.core.keys.UnitDoubleKey
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.objects.extensions.target
import app.aaps.core.objects.profile.ProfileSealed
import app.aaps.plugins.aps.openAPSBoost.BoostBgPoint
import app.aaps.plugins.aps.openAPSBoost.BoostShadowEngine
import app.aaps.plugins.aps.openAPSBoost.BoostShadowInput
import app.aaps.plugins.aps.openAPSBoost.BoostTddInputs
import app.aaps.plugins.aps.openAPSBoostV5.MEAL_ANNOUNCED_BOLUS_WINDOW_MS
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile
import kotlin.math.min

/**
 * Boost shadow mode inside AIMI.
 *
 * When `BooleanKey.OApsAIMIBoostShadow` is on, every AIMI loop also runs Boost 6.3.3 with Boost's own
 * ISF (TDD-based dynamic ISF), on the same glucose, IOB and meal data. The result is added as one
 * line to the reason text (so it reaches Nightscout) and the full Boost reason goes to the log.
 *
 * The shadow never changes the AIMI result: it does not touch the SMB, the temp basal or any other
 * field of the RT apart from appending to the reason. It writes no temp target, no preference and no
 * database entry. Any error is caught and logged, so the loop always goes on.
 */
class AimiBoostShadow(
    private val preferences: Preferences,
    private val persistenceLayer: PersistenceLayer,
    private val tddCalculator: TddCalculator,
    private val profileUtil: ProfileUtil,
    private val aapsLogger: AAPSLogger,
) {

    private val engine by lazy { BoostShadowEngine(profileUtil, aapsLogger) }

    /** Identity of the profile switch seen on the previous cycle; null before the first. */
    @Volatile private var lastProfileSwitchKey: Long? = null

    /**
     * Runs one shadow cycle and appends its summary to [rt]'s reason.
     *
     * [maxIob], [maxBasal] and the SMB switches are the values AIMI itself uses this cycle, so both
     * algorithms work inside the same limits.
     */
    suspend fun runIfEnabled(
        rt: RT,
        nowMs: Long,
        glucoseStatus: GlucoseStatus,
        currentTemp: CurrentTemp,
        iobArray: Array<IobTotal>,
        mealData: MealData,
        profile: Profile,
        insulinPeakMin: Int,
        currentBasal: Double,
        maxIob: Double,
        maxBasal: Double,
        bolusIncrement: Double,
        skipNeutralTemps: Boolean,
        microBolusAllowed: Boolean,
        flatBGsDetected: Boolean,
        enableUam: Boolean,
        smbSwitches: SmbSwitches,
        outUnits: String,
    ) {
        if (!preferences.get(BooleanKey.OApsAIMIBoostShadow)) return
        try {
            val input = buildInput(
                nowMs, glucoseStatus, currentTemp, iobArray, mealData, profile, insulinPeakMin, currentBasal, maxIob, maxBasal,
                bolusIncrement, skipNeutralTemps, microBolusAllowed, flatBGsDetected, enableUam, smbSwitches, outUnits
            )
            val result = engine.run(input)
            rt.reason.append("; ").append(result.summary)
            aapsLogger.debug(LTag.APS, "${result.summary}\nBoost shadow reason: ${result.fullReason}\nBoost shadow ISF: ${result.isf.isfDebug}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            aapsLogger.error(LTag.APS, "Boost shadow failed (AIMI result unchanged)", e)
        }
    }

    /** The SMB switches AIMI resolved this cycle (SMB master switch and advanced filtering included). */
    data class SmbSwitches(
        val withCob: Boolean,
        val withTempTarget: Boolean,
        val withHighTempTarget: Boolean,
        val always: Boolean,
        val afterCarbs: Boolean,
    )

    private suspend fun buildInput(
        now: Long,
        gs: GlucoseStatus,
        currentTemp: CurrentTemp,
        iobArray: Array<IobTotal>,
        mealData: MealData,
        profile: Profile,
        insulinPeakMin: Int,
        currentBasal: Double,
        maxIob: Double,
        maxBasal: Double,
        bolusIncrement: Double,
        skipNeutralTemps: Boolean,
        microBolusAllowed: Boolean,
        flatBGsDetected: Boolean,
        enableUam: Boolean,
        smb: SmbSwitches,
        outUnits: String,
    ): BoostShadowInput {
        val tempTarget = persistenceLayer.getTemporaryTargetActiveAt(now)

        // TDD parts for Boost's own ISF, as Boost reads them.
        val tdd = BoostTddInputs(
            tdd7D = tddCalculator.averageTDD(tddCalculator.calculate(7, allowMissingDays = true))?.data?.totalAmount,
            tdd1D = tddCalculator.averageTDD(tddCalculator.calculate(1, allowMissingDays = true))?.data?.totalAmount,
            tddLast24H = tddCalculator.calculateDaily(-24, 0)?.totalAmount,
            tddLast4H = tddCalculator.calculateDaily(-4, 0)?.totalAmount,
            tddLast8to4H = tddCalculator.calculateDaily(-8, -4)?.totalAmount,
        )

        val recentBg = persistenceLayer.getBgReadingsDataFromTimeToTime(now - 60 * 60_000L, now, true)
            .map { BoostBgPoint(it.timestamp, it.value) }

        // SMBs of the last 12 h. A failed read gives null, and Boost then treats the 60-min cap as reached.
        val smbs = runCatching {
            persistenceLayer.getBolusesFromTimeToTime(now - 12 * 60 * 60_000L, now, false)
                .filter { it.type == BS.Type.SMB && it.isValid }
        }.getOrNull()
        val smbVolume60 = smbs?.filter { it.timestamp >= now - 60 * 60_000L }?.sumOf { it.amount }
        val timeSinceLastSmb = smbs?.firstOrNull()?.let { min(720.0, (now - it.timestamp) / 60_000.0) } ?: 720.0

        val mealAnnounced = runCatching {
            persistenceLayer.getBolusesFromTimeToTime(now - MEAL_ANNOUNCED_BOLUS_WINDOW_MS, now, true)
                .any { it.type == BS.Type.NORMAL && it.amount > 0.0 }
        }.getOrDefault(false)

        // Steps come from the database (watch or phone records). Boost's own phone step sensor is not used.
        val steps = runCatching { persistenceLayer.getStepsCountFromTimeToTime(now - 15 * 60_000L, now) }
            .getOrDefault(emptyList()).maxByOrNull { it.timestamp }

        val runningMode = runCatching { persistenceLayer.getRunningModeActiveAt(now).mode }.getOrNull()
        val pumpSuspended = runningMode == RM.Mode.DISCONNECTED_PUMP || runningMode == RM.Mode.SUSPENDED_BY_PUMP

        return BoostShadowInput(
            nowMs = now,
            glucoseStatus = gs,
            currentTemp = currentTemp,
            iobArray = iobArray,
            mealData = mealData,
            // Boost's own ISF is TDD based (BoostSettings.useTdd), and then oref autosens is not used.
            orefAutosensRatio = 1.0,
            microBolusAllowed = microBolusAllowed,
            flatBGsDetected = flatBGsDetected,
            profileIsfMgdl = profile.getIsfMgdl("AimiBoostShadow"),
            profilePercent = (profile as? ProfileSealed.EPS)?.value?.originalPercentage ?: 100,
            profileMinBg = profile.getTargetLowMgdl(),
            profileMaxBg = profile.getTargetHighMgdl(),
            profileTargetBg = profile.getTargetMgdl(),
            tempTargetMinBg = tempTarget?.lowTarget,
            tempTargetMaxBg = tempTarget?.highTarget,
            tempTargetBg = tempTarget?.target(),
            carbRatio = profile.getIc(),
            insulinPeakMin = insulinPeakMin,
            currentBasal = currentBasal,
            maxDailyBasal = profile.getMaxDailyBasal(),
            maxBasal = maxBasal,
            maxIob = maxIob,
            bolusIncrement = bolusIncrement,
            skipNeutralTemps = skipNeutralTemps,
            maxDailySafetyMultiplier = preferences.get(DoubleKey.ApsMaxDailyMultiplier),
            currentBasalSafetyMultiplier = preferences.get(DoubleKey.ApsMaxCurrentBasalMultiplier),
            lgsThresholdMgdl = profileUtil.convertToMgdlDetect(preferences.get(UnitDoubleKey.ApsLgsThreshold)).toInt(),
            enableUam = enableUam,
            smbInterval = preferences.get(IntKey.ApsMaxSmbFrequency),
            enableSmbWithCob = smb.withCob,
            enableSmbWithTempTarget = smb.withTempTarget,
            allowSmbWithHighTempTarget = smb.withHighTempTarget,
            enableSmbAlways = smb.always,
            enableSmbAfterCarbs = smb.afterCarbs,
            maxSmbBasalMinutes = preferences.get(IntKey.ApsMaxMinutesOfBasalToLimitSmb),
            maxUamSmbBasalMinutes = preferences.get(IntKey.ApsUamMaxMinutesOfBasalToLimitSmb),
            carbsReqThreshold = preferences.get(IntKey.ApsCarbsRequestThreshold),
            autosensMax = preferences.get(DoubleKey.AutosensMax),
            autosensMin = preferences.get(DoubleKey.AutosensMin),
            halfBasalExerciseTarget = SMBDefaults.half_basal_exercise_target,
            exerciseMode = SMBDefaults.exercise_mode,
            maxCob = SMBDefaults.maxCOB,
            remainingCarbsCap = SMBDefaults.remainingCarbsCap,
            a52RiskEnable = SMBDefaults.A52_risk_enable,
            outUnits = outUnits,
            tdd = tdd,
            recentBg = recentBg,
            recentSmbVolume60Min = smbVolume60,
            timeSinceLastSmbMin = timeSinceLastSmb,
            steps5Min = steps?.steps5min ?: 0,
            steps15Min = steps?.steps15min ?: 0,
            steps30Min = steps?.steps30min ?: 0,
            steps60Min = steps?.steps60min ?: 0,
            stepsAgeMs = steps?.let { now - it.timestamp },
            mealAnnounced = mealAnnounced,
            profileSwitched = profileSwitchedSinceLastCycle(now),
            pumpDisconnected = pumpSuspended,
            loopSuspended = runningMode?.let { it.pausesLoopExecution() && !pumpSuspended } == true,
        )
    }

    private suspend fun profileSwitchedSinceLastCycle(now: Long): Boolean {
        val key = runCatching { persistenceLayer.getProfileSwitchActiveAt(now)?.let { if (it.id != 0L) it.id else it.timestamp } ?: 0L }
            .getOrNull() ?: return false
        val previous = lastProfileSwitchKey
        lastProfileSwitchKey = key
        return previous != null && previous != key
    }
}
