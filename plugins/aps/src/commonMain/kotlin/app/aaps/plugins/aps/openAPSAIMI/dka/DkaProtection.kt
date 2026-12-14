package app.aaps.plugins.aps.openAPSAIMI.dka

import app.aaps.core.data.model.TE
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.DkaStatus
import app.aaps.core.interfaces.aps.RT
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.DoubleKey
import app.aaps.core.keys.interfaces.Preferences

/**
 * The DKA protection as one step that any APS plugin can run on its decision ([RT]).
 *
 * It was written inside `OpenAPSAIMIPlugin`. It now lives here, so a second algorithm (Boost) can
 * use the same protection without a copy. The behaviour is the same as before: it collects the
 * history the guard needs and hands it to [AimiDkaCoordinator], which does the work.
 *
 * Call [registerPreferences] and [migrate] once when the plugin starts, and [run] once per loop
 * tick, after the last change to the SMB and the temp basal and before the RT becomes the APS
 * result. [run] never throws: a failure is logged and the loop goes on.
 *
 * Keep one instance per plugin: the coordinator remembers when it last notified.
 */
class DkaProtection(
    private val preferences: Preferences,
    rh: TextResolver,
    notificationManager: NotificationManager,
    private val aapsLogger: AAPSLogger,
    profileUtil: ProfileUtil,
    dkaStatus: DkaStatus?,
    private val persistenceLayer: PersistenceLayer,
    private val tddCalculator: TddCalculator,
    private val dateUtil: DateUtil
) {

    private val coordinator = AimiDkaCoordinator(preferences, rh, notificationManager, aapsLogger, profileUtil, dkaStatus)

    /** Registers every DKA setting. Safe to call more than once. */
    fun registerPreferences() {
        preferences.registerPreferences(AimiDkaBooleanKey.entries)
        preferences.registerPreferences(AimiDkaIntKey.entries)
        preferences.registerPreferences(AimiDkaUnitDoubleKey.entries)
        preferences.registerPreferences(AimiDkaStringKey.entries)
        preferences.registerPreferences(AimiDkaDoubleStateKey.entries)
        preferences.registerPreferences(AimiDkaLongStateKey.entries)
        preferences.registerPreferences(AimiDkaIntStateKey.entries)
    }

    /**
     * The DKA floor percentage used to allow up to 100. A value an older build stored above the
     * new maximum is written back into range, so the screen and the loop agree. Safe on every
     * start: a value already in range is left alone. See [AimiDkaFloorPercentMigration].
     */
    fun migrate() {
        AimiDkaFloorPercentMigration.capStored(preferences)?.let {
            aapsLogger.info(LTag.APS, "AIMI DKA floor percent capped to the key range: $it")
        }
    }

    /**
     * Runs the protection on [rt]: risk notification, optional SMB pause, semaglutide basal floor.
     *
     * @param bgMgdl current glucose (mg/dL), null when there is none
     * @param iob insulin on board (U)
     * @param cobGrams carbs on board (g)
     * @param scheduledBasalUph scheduled basal rate right now (U/h), with the profile percentage
     * @param currentTemp the temp basal that runs now
     * @param fallbackTdd TDD to use when the 7-day average cannot be calculated
     */
    suspend fun run(
        rt: RT,
        bgMgdl: Double?,
        iob: Double,
        cobGrams: Double,
        scheduledBasalUph: Double,
        currentTemp: CurrentTemp,
        fallbackTdd: Double
    ) {
        runCatching {
            val now = dateUtil.now()
            val bgHistory = persistenceLayer.getBgReadingsDataFromTime(now - 6L * 60 * 60 * 1000, ascending = false)
                .map { gv -> BgPoint(gv.timestamp, gv.value) }
            val delivered3h = tddCalculator.calculateDaily(-3, 0)?.totalAmount ?: 0.0
            val tdd7 = tddCalculator.averageTDD(tddCalculator.calculate(7, allowMissingDays = false))?.data?.totalAmount
                ?: fallbackTdd
            val lastSiteChange = persistenceLayer
                .getTherapyEventDataFromTime(now - 7L * 24 * 60 * 60 * 1000, TE.Type.CANNULA_CHANGE, true)
                .lastOrNull()?.timestamp
            coordinator.process(
                rt,
                AimiDkaCoordinator.Inputs(
                    nowMs = now,
                    bgMgdl = bgMgdl,
                    bgHistory = bgHistory,
                    insulinDelivered3h = delivered3h,
                    iob = iob,
                    cobGrams = cobGrams,
                    tdd = tdd7,
                    lastSiteChangeMs = lastSiteChange,
                    scheduledBasalUph = scheduledBasalUph,
                    maxBasalUph = maxOf(preferences.get(DoubleKey.ApsMaxBasal), scheduledBasalUph),
                    runningTempRateUph = currentTemp.rate,
                    runningTempMinutes = currentTemp.duration
                )
            )
        }.onFailure { e -> aapsLogger.error(LTag.APS, "AIMI DKA protection failed", e) }
    }
}
