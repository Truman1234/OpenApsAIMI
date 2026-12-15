package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.GlucoseStatus
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.utils.Round
import app.aaps.plugins.aps.openAPSBoostV5.DetermineBasalBoostV5
import app.aaps.plugins.aps.openAPSBoostV5.MealHypothesis
import app.aaps.plugins.aps.openAPSBoostV5.V5Inputs
import app.aaps.plugins.aps.openAPSBoostV5.V5StateStore
import app.aaps.plugins.aps.openAPSBoostV5.formatGateReduction
import app.aaps.plugins.aps.openAPSBoostV5.v5MaxDelta
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs
import kotlin.math.max
import kotlin.time.Instant

/** A BG reading for the shadow run, in mg/dL. */
internal data class BoostBgPoint(val timestamp: Long, val value: Double)

/**
 * Everything one shadow cycle reads. The caller (the AIMI plugin) gathers it from the same data
 * AIMI uses this cycle. All BG values are in mg/dL, all rates in U/h, all insulin in U.
 */
internal data class BoostShadowInput(
    val nowMs: Long,
    val glucoseStatus: GlucoseStatus,
    val currentTemp: CurrentTemp,
    val iobArray: Array<IobTotal>,
    val mealData: MealData,
    /** oref autosens ratio, 1.0 when autosens is off. Not AIMI's own ratio. */
    val orefAutosensRatio: Double,
    val microBolusAllowed: Boolean,
    val flatBGsDetected: Boolean,
    // Profile
    val profileIsfMgdl: Double,
    val profilePercent: Int,
    val profileMinBg: Double,
    val profileMaxBg: Double,
    val profileTargetBg: Double,
    val tempTargetMinBg: Double?,
    val tempTargetMaxBg: Double?,
    val tempTargetBg: Double?,
    val carbRatio: Double,
    val insulinPeakMin: Int,
    val currentBasal: Double,
    val maxDailyBasal: Double,
    val maxBasal: Double,
    val maxIob: Double,
    val bolusIncrement: Double,
    val skipNeutralTemps: Boolean,
    // oref / SMB settings, the same values AIMI reads
    val maxDailySafetyMultiplier: Double,
    val currentBasalSafetyMultiplier: Double,
    val lgsThresholdMgdl: Int?,
    val enableUam: Boolean,
    val smbInterval: Int,
    val enableSmbWithCob: Boolean,
    val enableSmbWithTempTarget: Boolean,
    val allowSmbWithHighTempTarget: Boolean,
    val enableSmbAlways: Boolean,
    val enableSmbAfterCarbs: Boolean,
    val maxSmbBasalMinutes: Int,
    val maxUamSmbBasalMinutes: Int,
    val carbsReqThreshold: Int,
    val autosensMax: Double,
    val autosensMin: Double,
    val halfBasalExerciseTarget: Int,
    val exerciseMode: Boolean,
    val maxCob: Int,
    val remainingCarbsCap: Int,
    val a52RiskEnable: Boolean,
    val outUnits: String,
    // History
    val tdd: BoostTddInputs,
    /** BG readings of the last 60 minutes, oldest first. */
    val recentBg: List<BoostBgPoint>,
    /** SMB volume of the last 60 min, or null when the query failed (then the cap counts as reached). */
    val recentSmbVolume60Min: Double?,
    val timeSinceLastSmbMin: Double,
    val steps5Min: Int,
    val steps15Min: Int,
    val steps30Min: Int,
    val steps60Min: Int,
    /** Age of the newest step record, null when there is none. */
    val stepsAgeMs: Long?,
    val mealAnnounced: Boolean,
    val profileSwitched: Boolean,
    val pumpDisconnected: Boolean,
    val loopSuspended: Boolean,
)

/** What Boost would have done this cycle. Nothing here is ever sent to the pump. */
internal data class BoostShadowResult(
    /** The SMB Boost would give after the V6 override, in U. */
    val wouldSmbU: Double,
    /** V1 (tier engine) SMB before the V6 override, in U. */
    val v1SmbU: Double,
    val wouldRateUph: Double?,
    val wouldDurationMin: Int?,
    val isf: BoostIsfResult,
    val boostActive: Boolean,
    val activityState: String,
    val v6State: String?,
    val v6Dose: Double?,
    val eventualBg: Double?,
    val insulinReq: Double?,
    val mlHypoRisk: Double?,
    val mlMealLikely: Double?,
    /** One short line for the AIMI reason text. */
    val summary: String,
    /** The full Boost reason text, for the log. */
    val fullReason: String,
)

/**
 * Runs Boost 6.3.3 next to AIMI, for comparison only.
 *
 * This is the shadow version of `OpenAPSBoostPlugin.runEngine` from Boost. It builds the Boost
 * profile with Boost's own ISF (TDD-based dynamic ISF), runs the V1 tier engine and the V6 meal
 * state machine, and applies the V6 override rules, to get the dose Boost would give. It never writes
 * anything: no temp target, no preference, no database entry, and the result never reaches the pump.
 *
 * Parts of Boost that are not in this shadow run, on purpose:
 * - Sleep detector and heart rate: AIMI has no Boost sleep feed. Only the night window (clock) is used.
 * - Post-exercise recovery: it writes a temp target, so it is off.
 * - Confirm tranche, primer, pre-meal target, tight-ramp trial: off, as in Boost's default settings.
 * - The V6 state and the ML ring buffer are kept in memory only. After an app restart V6 starts at IDLE.
 */
internal class BoostShadowEngine(
    profileUtil: ProfileUtil,
    private val aapsLogger: AAPSLogger,
    private val settings: BoostSettings = BoostSettings(),
) {

    private val determineBasalBoost = DetermineBasalBoost(profileUtil)
    private val determineBasalBoostV5 = DetermineBasalBoostV5()
    private val riskModel = BoostRiskModel(aapsLogger)
    private val mealModel = BoostMealModel(aapsLogger)
    private var v6StateText = ""
    private val v6Store = V5StateStore(loadRaw = { v6StateText }, saveRaw = { v6StateText = it }, aapsLogger = aapsLogger)

    fun run(i: BoostShadowInput): BoostShadowResult {
        val now = i.nowMs
        val gs = i.glucoseStatus

        // Targets: Boost clamps them to its own limits.
        val isTempTarget = i.tempTargetBg != null
        val minBg = i.tempTargetMinBg?.coerceIn(BoostSeams.BOOST_LIMIT_TEMP_MIN_BG) ?: Round.roundTo(i.profileMinBg, 0.1).coerceIn(BoostSeams.BOOST_LIMIT_MIN_BG)
        val maxBg = i.tempTargetMaxBg?.coerceIn(BoostSeams.BOOST_LIMIT_TEMP_MAX_BG) ?: Round.roundTo(i.profileMaxBg, 0.1).coerceIn(BoostSeams.BOOST_LIMIT_MAX_BG)
        val targetBg = i.tempTargetBg?.coerceIn(BoostSeams.BOOST_LIMIT_TEMP_TARGET_BG) ?: i.profileTargetBg.coerceIn(BoostSeams.BOOST_LIMIT_TARGET_BG)

        // 1. Boost gate and activity
        val activity = activity(now, isTempTarget, targetBg, minBg, maxBg, i)

        // 2. Insulin divisor and Boost's own ISF
        val insulinPeak = i.insulinPeakMin.coerceIn(30, 75)
        val insulinDivisor = boostInsulinDivisor(i.insulinPeakMin)
        val profileScale = activity.profileSwitch.toDouble() / 100.0
        val isf = calculateBoostIsf(
            profileSens = i.profileIsfMgdl / profileScale,
            profilePercent = activity.profileSwitch,
            targetBg = targetBg,
            insulinDivisor = insulinDivisor,
            glucoseValue = gs.glucose,
            isTempTarget = isTempTarget,
            orefAutosensRatio = i.orefAutosensRatio,
            autosensMax = i.autosensMax,
            autosensMin = i.autosensMin,
            halfBasalTarget = i.halfBasalExerciseTarget.toDouble(),
            tddInputs = i.tdd,
            settings = settings
        )
        if (isf.profileFallback) aapsLogger.info(LTag.APS, "Boost shadow: dynISF profile fallback, tdd=${Round.roundTo(isf.tdd, 0.1)}")

        // 3. Sensitivity ratio for basal, targets and CR. A new object: AIMI's autosens result is not touched.
        val autosens = AutosensResult(
            ratio = BoostSeams.selectSensitivityRatio(settings.useTdd, settings.autosensWhenNoTdd, isf.ratio, i.orefAutosensRatio)
        )
        val currentBasal = if (activity.profileSwitch != 100) i.currentBasal * profileScale else i.currentBasal

        // 4. Recent low and braking signal
        val recentLowBG = i.recentBg.minOfOrNull { it.value } ?: 999.0
        val recentLowBG45Min = i.recentBg.filter { it.timestamp >= now - 45 * 60_000L }.minOfOrNull { it.value } ?: 999.0
        val recentBrakingProduct = i.recentBg.windowed(3).mapNotNull { w ->
            val delta1 = w[1].value - w[0].value
            val delta2 = w[2].value - w[1].value
            val improvement = delta2 - delta1
            if (delta2 < 0 && improvement > 0) abs(delta2) * improvement else null
        }.maxOrNull() ?: 0.0

        // 5. Boost profile
        val profile = OapsProfileBoost(
            dynIsfMode = true,
            dia = 0.0,
            min_5m_carbimpact = 0.0,
            max_iob = i.maxIob,
            max_daily_basal = i.maxDailyBasal,
            max_basal = i.maxBasal,
            min_bg = activity.minBg,
            max_bg = activity.maxBg,
            target_bg = activity.targetBg,
            carb_ratio = i.carbRatio,
            sens = i.profileIsfMgdl,
            autosens_adjust_targets = false,
            max_daily_safety_multiplier = i.maxDailySafetyMultiplier,
            current_basal_safety_multiplier = i.currentBasalSafetyMultiplier,
            lgsThreshold = i.lgsThresholdMgdl,
            high_temptarget_raises_sensitivity = settings.highTtRaisesSens,
            low_temptarget_lowers_sensitivity = settings.lowTtLowersSens,
            sensitivity_raises_target = true,
            resistance_lowers_target = true,
            adv_target_adjustments = true,
            exercise_mode = i.exerciseMode,
            half_basal_exercise_target = i.halfBasalExerciseTarget,
            maxCOB = i.maxCob,
            skip_neutral_temps = i.skipNeutralTemps,
            remainingCarbsCap = i.remainingCarbsCap,
            enableUAM = i.enableUam,
            A52_risk_enable = i.a52RiskEnable,
            SMBInterval = i.smbInterval,
            enableSMB_with_COB = i.enableSmbWithCob,
            enableSMB_with_temptarget = i.enableSmbWithTempTarget,
            allowSMB_with_high_temptarget = i.allowSmbWithHighTempTarget,
            enableSMB_always = i.enableSmbAlways,
            enableSMB_after_carbs = i.enableSmbAfterCarbs,
            maxSMBBasalMinutes = i.maxSmbBasalMinutes,
            maxUAMSMBBasalMinutes = i.maxUamSmbBasalMinutes,
            bolus_increment = i.bolusIncrement,
            carbsReqThreshold = i.carbsReqThreshold,
            current_basal = currentBasal,
            temptargetSet = isTempTarget,
            autosens_max = i.autosensMax,
            out_units = i.outUnits,
            dynISFBgCap = settings.dynIsfBgCapMgdl,
            dynISFBgCapped = isf.bgCapped,
            sensNormalTarget = isf.sensNormalTarget,
            normalTarget = settings.dynIsfNormalTargetMgdl,
            dynISFvelocity = isf.dynIsfVelocity,
            insulinPeak = insulinPeak,
            variable_sens = isf.variableSens,
            insulinDivisor = insulinDivisor,
            TDD = isf.tdd,
            boostActive = activity.boostActive,
            profileSwitch = activity.profileSwitch,
            boost_bolus = settings.boostBolusU,
            boost_maxIOB = minOf(settings.boostMaxIobU, i.maxIob),
            Boost_InsulinReq = settings.boostInsulinReqPct,
            boost_scale = settings.boostScale,
            boost_percent_scale = settings.percentScaleFactor,
            enableBoostPercentScale = settings.enablePercentScale,
            enableCircadianISF = settings.enableCircadianIsf,
            allowBoost_with_high_temptarget = settings.allowWithHighTt,
            recentSteps5Minutes = activity.steps5,
            recentSteps15Minutes = activity.steps15,
            recentSteps30Minutes = activity.steps30,
            recentSteps60Minutes = activity.steps60,
            recentLowBG = recentLowBG,
            recentBrakingProduct = recentBrakingProduct,
            boostDebugReason = activity.debug,
            isfDebugReason = isf.isfDebug,
            activity_state = activity.state,
            v5_exerciseActive = v5ExerciseActive(activity.state),
            v5_inPostExerciseWindow = false,
            v5_exerciseSubclass = activity.state,
        )

        // 6. Cumulative SMB cap. A failed query counts as at the cap (fail closed), as in Boost.
        val cumulativeCap = settings.cumulativeSmbCap60MinU
        val smbVolume60 = i.recentSmbVolume60Min ?: if (cumulativeCap > 0.0) cumulativeCap else 0.0

        // 7. V1 tier engine
        val rt = determineBasalBoost.determine_basal(
            glucose_status = gs,
            currenttemp = i.currentTemp,
            iob_data_array = i.iobArray,
            profile = profile,
            autosens_data = autosens,
            meal_data = i.mealData,
            microBolusAllowed = i.microBolusAllowed,
            currentTime = now,
            flatBGsDetected = i.flatBGsDetected,
            riskModel = riskModel,
            mealModel = mealModel,
            recentSmbVolume60Min = smbVolume60,
            cumulativeSmbCap60Min = cumulativeCap,
            recentLowBG45Min = recentLowBG45Min,
            timeSinceLastSmbMin = i.timeSinceLastSmbMin,
            postRescueTightRampCap = null
        )
        val v1Units = rt.units ?: 0.0

        // 8. V6 meal state machine
        val inPostRescueWindow = recentLowBG45Min < DetermineBasalBoost.POST_RESCUE_LOW_THRESHOLD_MGDL
        val v6 = try {
            val inputs = v6Inputs(rt, gs, i, profile, inPostRescueWindow)
            determineBasalBoostV5.decide(inputs, v6Store.load()).also { v6Store.save(it.newPersistedState) }
        } catch (e: Exception) {
            aapsLogger.error(LTag.APS, "Boost shadow: V6 failed", e)
            null
        }

        // 9. V6 override, as in Boost (V6 active, no tranche, no primer)
        val cumulativeCapReached = cumulativeCap > 0.0 && smbVolume60 >= cumulativeCap
        val v1LowSuspend = rt.reason.contains(DetermineBasalBoost.LOW_SUSPEND_TAG)
        var would = v1Units
        val note: String
        if (i.microBolusAllowed && v6 != null && !cumulativeCapReached && !v1LowSuspend && activity.boostActive) {
            val inMealState = v6.mealHypothesis == MealHypothesis.CONFIRMED ||
                v6.mealHypothesis == MealHypothesis.COMMITTED ||
                v6.velocityBudgetExempt ||
                (v6.primerBolusU > 0.0 && !v6.primerUseTempBasal)
            val caps = BoostSeams.applyV6OverrideCaps(inMealState, inPostRescueWindow, v6.finalDose, v1Units, recentLowBG45Min)
            would = caps.dose
            note = "V6 drove SMB${caps.capNote}"
        } else if (v6 != null && cumulativeCapReached) {
            would = 0.0
            note = "V6 suppressed (cumulative SMB cap)"
        } else if (v6 != null && !activity.boostActive) {
            note = "V6 skipped (Boost inactive)"
        } else if (v6 == null) {
            val orefSmb = BoostSeams.baseOrefSmb(
                insulinReq = rt.insulinReq ?: 0.0,
                iob = i.iobArray.firstOrNull()?.iob ?: 0.0,
                currentBasal = currentBasal,
                maxUamSmbBasalMinutes = i.maxUamSmbBasalMinutes,
                maxSmbBasalMinutes = i.maxSmbBasalMinutes,
                boostInsulinReqPct = settings.boostInsulinReqPct,
                bolusIncrement = i.bolusIncrement
            )
            would = BoostSeams.v6UnavailableSmb(rt.units, orefSmb) ?: 0.0
            note = "V6 unavailable"
        } else {
            note = "V1 SMB"
        }

        val summary = "Boost shadow: SMB ${Round.roundTo(would, 0.01)}U" +
            (rt.rate?.let { r -> ", TBR ${Round.roundTo(r, 0.01)}U/h" } ?: "") +
            " (V1 ${Round.roundTo(v1Units, 0.01)}U, V6 ${v6?.mealHypothesis ?: "-"} ${v6?.let { Round.roundTo(it.finalDose, 0.01) } ?: "-"}U, $note)" +
            ", ISF ${Round.roundTo(isf.variableSens, 0.1)} (TDD ${Round.roundTo(isf.tdd, 0.1)}${if (isf.profileFallback) ", profile fallback" else ""})" +
            ", ${if (activity.boostActive) "active" else "inactive"} ${activity.state}" +
            (v6?.let { ", gates ${formatGateReduction(it.phase3.reductions)}" } ?: "")

        return BoostShadowResult(
            wouldSmbU = would,
            v1SmbU = v1Units,
            wouldRateUph = rt.rate,
            wouldDurationMin = rt.duration,
            isf = isf,
            boostActive = activity.boostActive,
            activityState = activity.state,
            v6State = v6?.mealHypothesis?.name,
            v6Dose = v6?.finalDose,
            eventualBg = rt.eventualBG,
            insulinReq = rt.insulinReq,
            mlHypoRisk = rt.mlHypoRisk,
            mlMealLikely = rt.mlMealLikely,
            summary = summary,
            fullReason = rt.reason.toString()
        )
    }

    private class Activity(
        val boostActive: Boolean,
        val profileSwitch: Int,
        val minBg: Double,
        val maxBg: Double,
        val targetBg: Double,
        val state: String,
        val debug: String,
        val steps5: Int,
        val steps15: Int,
        val steps30: Int,
        val steps60: Int,
    )

    /**
     * Shadow version of `OpenAPSBoostPlugin.calculateBoostActivity`: the night window as a clock fact,
     * the high temp target rule, the lie-in failsafe and the step-based activity classification.
     * There is no sleep detector and no heart rate here (see the class note).
     */
    private fun activity(now: Long, isTempTarget: Boolean, targetBg: Double, minBg: Double, maxBg: Double, i: BoostShadowInput): Activity {
        val debug = StringBuilder()
        val midnight = localMidnightMs(now)
        val nightStartMs = midnight + settings.nightStartMin * 60_000L
        val nightEndMs = midnight + settings.nightEndMin * 60_000L
        val inNightWindow = NightWindow.contains(now, nightStartMs, nightEndMs)

        var boostActive = BoostSeams.boostGateOpen(nightSleepPeriod = false, inNightWindow = inNightWindow, v6Active = true, detectorSleeping = false)
        var disableReason = if (!boostActive) "Night window (clock)" else ""
        debug.append("Boost gate: window=$inNightWindow")

        if (boostActive && isTempTarget && !settings.allowWithHighTt && targetBg > settings.dynIsfNormalTargetMgdl) {
            boostActive = false
            disableReason = "High temp target ($targetBg > ${settings.dynIsfNormalTargetMgdl})"
        }

        val stepFeed = StepFeed.State(phoneLive = false, wearAgeMs = i.stepsAgeMs)
        val stepsAvailable = stepFeed.available
        val steps5 = if (stepsAvailable) i.steps5Min else 0
        val steps15 = if (stepsAvailable) i.steps15Min else 0
        val steps30 = if (stepsAvailable) i.steps30Min else 0
        val steps60 = if (stepsAvailable) i.steps60Min else 0
        debug.append("\nSteps: 5m=$steps5 15m=$steps15 30m=$steps30 60m=$steps60")
        if (!stepsAvailable) debug.append("\n${stepFeed.unavailableNote()}")

        val sleepInMs = (settings.sleepInHours * 3_600_000L).toLong()
        val sleepInActive = StepFeed.sleepInActive(stepsAvailable, now, nightEndMs, sleepInMs, steps60, settings.sleepInSteps)
        if (boostActive && StepFeed.lieInFailsafeEngages(sleepInActive, settings.nightModeEnabled, settings.nightModeAutoBySleep, detectorSleeping = false)) {
            boostActive = false
            disableReason = "Sleep-in failsafe (60m steps $steps60 < ${settings.sleepInSteps})"
        }

        val classification = classifyBoostActivity(
            BoostActivityInputs(
                raiseGateOpen = boostActive,
                isActive = (settings.activitySteps5 > 0 && steps5 > settings.activitySteps5)
                    || (settings.activitySteps15 > 0 && steps15 > settings.activitySteps15)
                    || (settings.activitySteps30 > 0 && steps30 > settings.activitySteps30)
                    || (settings.activitySteps60 > 0 && steps60 > settings.activitySteps60),
                hr = null,
                hrIntegrationEnabled = settings.hrIntegrationEnabled,
                hrStressDetection = settings.hrStressDetection,
                inactivityEligible = StepFeed.inactivityEligible(
                    stepsAvailable, i.profilePercent, steps60, settings.inactivitySteps,
                    sleepInActive = sleepInActive, asleep = false, inNightWindow = inNightWindow
                ),
                stepsAvailable = stepsAvailable,
                tempTargetSet = isTempTarget,
                profilePercent = i.profilePercent,
                activityPct = settings.activityPct,
                inactivityPct = settings.inactivityPct,
                minBg = minBg,
                maxBg = maxBg,
                targetBg = targetBg,
                recentSteps60Min = steps60,
                inactivitySteps = settings.inactivitySteps
            )
        )
        debug.append(classification.debug)
        debug.append(if (boostActive) "\nBOOST ACTIVE (${classification.state})" else "\nBOOST INACTIVE: $disableReason")
        return Activity(
            boostActive = boostActive,
            profileSwitch = classification.profileSwitch,
            minBg = classification.minBg,
            maxBg = classification.maxBg,
            targetBg = classification.targetBg,
            state = classification.state,
            debug = debug.toString(),
            steps5 = steps5,
            steps15 = steps15,
            steps30 = steps30,
            steps60 = steps60,
        )
    }

    /** Shadow version of `OpenAPSBoostV5Plugin.buildInputs`, with Boost's default settings. */
    private fun v6Inputs(rt: BoostRT, gs: GlucoseStatus, i: BoostShadowInput, opb: OapsProfileBoost, postRescueWindow: Boolean): V5Inputs {
        val hour = Instant.fromEpochMilliseconds(i.nowMs).toLocalDateTime(TimeZone.currentSystemDefault()).hour
        return V5Inputs(
            delta = gs.delta,
            shortAvgDelta = gs.shortAvgDelta,
            deltaAccl = 100.0 * (gs.delta - gs.shortAvgDelta) / max(abs(gs.shortAvgDelta), 2.0),
            bg = gs.glucose,
            eventualBg = rt.eventualBG ?: gs.glucose,
            targetBg = opb.target_bg,
            maxDelta = v5MaxDelta(gs.delta, gs.shortAvgDelta, gs.longAvgDelta),
            minGuardBg = shortHorizonMinGuard(rt) ?: rt.minGuardBG ?: gs.glucose,
            minGuardThreshold = opb.lgsThreshold?.toDouble() ?: 80.0,
            deltaHistory = listOf(gs.longAvgDelta, gs.shortAvgDelta, gs.delta),
            iob = i.iobArray.firstOrNull()?.iob ?: 0.0,
            maxIob = minOf(opb.boost_maxIOB, opb.max_iob),
            baseInsulinReq = (rt.insulinReq ?: 0.0).coerceAtLeast(0.0),
            roundSmbTo = i.bolusIncrement,
            enableSmbPreChecks = i.microBolusAllowed,
            mlHypoRisk = rt.mlHypoRisk,
            mlMealLikely = rt.mlMealLikely,
            riskAtProjectedIob = { projIob -> riskModel.predictAtProjectedIob(projIob) ?: (rt.mlHypoRisk ?: 0.0) },
            recentLowBg = opb.recentLowBG,
            cumulativeRise30min = max(0.0, gs.shortAvgDelta * 6.0),
            hour = hour,
            exerciseActive = opb.v5_exerciseActive,
            inPostExerciseWindow = opb.v5_inPostExerciseWindow,
            asleep = false,
            postRescueWindow = postRescueWindow,
            v1WouldDoseU = rt.units,
            composedFloorActive = false,
            velocityBudgetActive = false,
            fastCarbConfirmEnabled = settings.v6FastCarbConfirm,
            aggressiveEarlyConfirmEnabled = false,
            sensorQualityOk = !i.flatBGsDetected,
            profileSwitched = i.profileSwitched,
            pumpDisconnected = i.pumpDisconnected,
            loopSuspended = i.loopSuspended,
            timeJumpMinutes = 0.0,
            aggressionUserKnob = settings.v6Aggression,
            hypoCautionUserKnob = settings.v6HypoCaution,
            sensitivityUserKnob = settings.v6Sensitivity,
            confirmedCapU = settings.v6ConfirmedCapU,
            committedCapU = settings.v6CommittedCapU,
            primerCapU = settings.v6PrimerCapU,
            primerUseTempBasal = false,
            nowMs = i.nowMs,
            mealAnnounced = (rt.COB ?: 0.0) > 0.0 || i.mealAnnounced,
        )
    }

    /** Lowest predicted BG of the next 30 minutes, as in `OpenAPSBoostV5Plugin.shortHorizonMinGuard`. */
    private fun shortHorizonMinGuard(rt: BoostRT): Double? {
        val pred = rt.predBGs ?: return null
        val series = listOfNotNull(pred.IOB, pred.UAM, pred.ZT, pred.COB)
        if (series.isEmpty()) return null
        return series.mapNotNull { s -> s.take(6).minOrNull()?.toDouble() }.minOrNull()
    }

    private fun localMidnightMs(now: Long): Long {
        val t = Instant.fromEpochMilliseconds(now).toLocalDateTime(TimeZone.currentSystemDefault())
        val sinceMidnight = ((t.hour * 60L + t.minute) * 60L + t.second) * 1000L + t.nanosecond / 1_000_000
        return now - sinceMidnight
    }

}
