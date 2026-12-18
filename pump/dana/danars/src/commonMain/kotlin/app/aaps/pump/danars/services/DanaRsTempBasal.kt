package app.aaps.pump.danars.services

import app.aaps.core.data.pump.defs.PumpDescription
import app.aaps.core.data.time.T
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.TemporaryBasalStorage
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.interfaces.utils.Round
import app.aaps.core.ui.CoreUiStrings
import app.aaps.pump.dana.DanaPump
import app.aaps.pump.dana.DanaStrings
import app.aaps.pump.danars.comm.DanaRSPacketAPSBasalSetTemporaryBasal
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetCancelTemporaryBasal
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetTemporaryBasal
import app.aaps.pump.danars.comm.DanaRSPacketGeneralInitialScreenInformation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * The temp basal commands that talk to the pump. Each returns true when the pump accepted the command.
 *
 * [DanaRsTempBasalCommands] is the shared implementation. The Android plugin reaches it through its
 * bound `DanaRSService`, so there the calls go through the service.
 */
interface DanaRsTempBasalDriver {

    /** A temp basal of [percent] for whole hours */
    suspend fun tempBasal(percent: Int, durationInHours: Int): Boolean

    /** The special APS temp basal: above 100 % for 15 minutes, below 100 % for 30 minutes */
    suspend fun highTempBasal(percent: Int): Boolean

    /** A temp basal of 15 or 30 minutes, also through the APS command */
    suspend fun tempBasalShortDuration(percent: Int, durationInMinutes: Int): Boolean

    suspend fun tempBasalStop(): Boolean
}

/**
 * Sends the temp basal commands to a Dana RS / Dana-i and reads the pump history until AAPS knows what
 * the pump now runs.
 *
 * This is the temp basal part of the Android `DanaRSService`, moved here so Android and iOS run the
 * same steps. The connection is [link], the history comes from [statusReader].
 */
class DanaRsTempBasalCommands(
    private val aapsLogger: AAPSLogger,
    private val rxBus: RxBus,
    private val rh: TextResolver,
    private val danaPump: DanaPump,
    private val pumpSync: PumpSync,
    private val link: DanaRsLink,
    private val statusReader: DanaRsStatusReader,
    private val packets: Packets
) : DanaRsTempBasalDriver {

    /** The packets this class sends. Each call gives a new packet. */
    class Packets(
        val generalInitialScreenInformation: () -> DanaRSPacketGeneralInitialScreenInformation,
        val basalSetTemporaryBasal: () -> DanaRSPacketBasalSetTemporaryBasal,
        val apsBasalSetTemporaryBasal: () -> DanaRSPacketAPSBasalSetTemporaryBasal,
        val basalSetCancelTemporaryBasal: () -> DanaRSPacketBasalSetCancelTemporaryBasal
    )

    /**
     * Waits in real time, also inside a test with virtual time: the pump (or the emulator) answers in real time.
     * Replaces `SystemClock.sleep` of the Android service.
     */
    private suspend fun pause(ms: Long) = withContext(Dispatchers.Default) { delay(ms) }

    /**
     * Reads the pump history until AAPS has what the pump now runs, as [isKnown] tells, at most [HISTORY_READS] times.
     * AAPS takes Dana temp basals and extended boluses only from the history. A command the pump refused is read once.
     * @param accepted the pump answered the command with OK
     */
    suspend fun loadEventsUntil(accepted: Boolean, isKnown: (PumpSync.PumpState) -> Boolean): PumpSync.PumpState {
        var reads = 0
        var state: PumpSync.PumpState
        do {
            statusReader.loadEvents()
            reads++
            state = pumpSync.expectedPumpState()
        } while (accepted && !isKnown(state) && reads < HISTORY_READS && link.isConnected)
        if (accepted && !isKnown(state)) aapsLogger.warn(LTag.PUMPCOMM, "The pump history has no record of the command after $reads reads")
        return state
    }

    /** Stops a running temp basal first, as the pump does not replace one. False when the status could not be read. */
    private suspend fun stopRunningTempBasal(): Boolean {
        val status = packets.generalInitialScreenInformation()
        link.sendMessage(status)
        if (status.failed) return false
        if (status.isTempBasalInProgress) {
            rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.stoppingtempbasal)))
            link.sendMessage(packets.basalSetCancelTemporaryBasal())
            pause(500)
        }
        return true
    }

    private fun isPercentKnown(percent: Int): (PumpSync.PumpState) -> Boolean =
        { state -> state.temporaryBasal?.let { tbr -> !tbr.isAbsolute && tbr.rate.toInt() == percent } == true }

    override suspend fun tempBasal(percent: Int, durationInHours: Int): Boolean {
        if (!link.isConnected) return false
        if (!stopRunningTempBasal()) return false
        rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.settingtempbasal)))
        val msgTBR = packets.basalSetTemporaryBasal().with(percent, durationInHours)
        link.sendMessage(msgTBR)
        pause(200)
        val tbr = loadEventsUntil(msgTBR.success(), isPercentKnown(percent)).temporaryBasal
        danaPump.fromTemporaryBasal(tbr)
        rxBus.send(EventPumpStatusChanged(EventPumpStatusChanged.Status.DISCONNECTING))
        return msgTBR.success()
    }

    override suspend fun highTempBasal(percent: Int): Boolean {
        if (!stopRunningTempBasal()) return false
        rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.settingtempbasal)))
        val msgTBR = packets.apsBasalSetTemporaryBasal().with(percent)
        link.sendMessage(msgTBR)
        val tbr = loadEventsUntil(msgTBR.success(), isPercentKnown(percent)).temporaryBasal
        danaPump.fromTemporaryBasal(tbr)
        rxBus.send(EventPumpStatusChanged(EventPumpStatusChanged.Status.DISCONNECTING))
        return msgTBR.success()
    }

    override suspend fun tempBasalShortDuration(percent: Int, durationInMinutes: Int): Boolean {
        if (durationInMinutes != 15 && durationInMinutes != 30) {
            aapsLogger.error(LTag.PUMPCOMM, "Wrong duration param")
            return false
        }
        if (!stopRunningTempBasal()) return false
        rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.settingtempbasal)))
        val msgTBR = packets.apsBasalSetTemporaryBasal().with(percent)
        link.sendMessage(msgTBR)
        val tbr = loadEventsUntil(msgTBR.success(), isPercentKnown(percent)).temporaryBasal
        aapsLogger.debug(LTag.PUMPCOMM, "Expected TBR found: $tbr")
        danaPump.fromTemporaryBasal(tbr)
        rxBus.send(EventPumpStatusChanged(EventPumpStatusChanged.Status.DISCONNECTING))
        return msgTBR.success()
    }

    override suspend fun tempBasalStop(): Boolean {
        if (!link.isConnected) return false
        rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.stoppingtempbasal)))
        val msgCancel = packets.basalSetCancelTemporaryBasal()
        link.sendMessage(msgCancel)
        val tbr = loadEventsUntil(msgCancel.success()) { it.temporaryBasal == null }.temporaryBasal
        danaPump.fromTemporaryBasal(tbr)
        rxBus.send(EventPumpStatusChanged(EventPumpStatusChanged.Status.DISCONNECTING))
        return msgCancel.success()
    }

    companion object {

        /** How many times a command's history is read before AAPS goes on without its record. */
        const val HISTORY_READS = 3
    }
}

/**
 * The temp basal decisions of the Dana RS / Dana-i pump plugin: which percent, which pump command, and
 * the result for AAPS. Moved here from the Android `DanaRSPlugin` so the iOS pump makes the same decisions.
 *
 * @param baseBasalRate the base basal rate the pump runs now, in U/h
 * @param driver sends the commands. Null when no connection to the pump exists (on Android: no bound service).
 */
class DanaRsTempBasalLogic(
    private val aapsLogger: AAPSLogger,
    private val rh: TextResolver,
    private val dateUtil: DateUtil,
    private val danaPump: DanaPump,
    private val temporaryBasalStorage: TemporaryBasalStorage,
    private val pumpEnactResultProvider: () -> PumpEnactResult,
    private val pumpDescription: () -> PumpDescription,
    private val baseBasalRate: () -> Double,
    private val driver: () -> DanaRsTempBasalDriver?
) {

    // This is called from APS
    suspend fun setTempBasalAbsolute(absoluteRate: Double, durationInMinutes: Int, enforceNew: Boolean, tbrType: PumpSync.TemporaryBasalType): PumpEnactResult {
        val base = baseBasalRate()
        var doTempOff = base - absoluteRate == 0.0
        val doLowTemp = absoluteRate < base
        val doHighTemp = absoluteRate > base

        var percentRate = 0
        // Any basal less than 0.10u/h will be dumped once per hour, not every 4 minutes. So if it's less than .10u/h, set a zero temp.
        if (absoluteRate >= 0.10) {
            percentRate = DanaPump.tempBasalPercent(absoluteRate, base)
        } else {
            aapsLogger.debug(LTag.PUMP, "setTempBasalAbsolute: Requested basal < 0.10u/h. Setting 0u/h (doLowTemp || doHighTemp)")
        }
        percentRate = if (percentRate < 100) Round.ceilTo(percentRate.toDouble(), 10.0).toInt() else Round.floorTo(percentRate.toDouble(), 10.0).toInt()
        if (percentRate > 500) // Special high temp 500/15min
            percentRate = 500

        if (percentRate == 100) doTempOff = true

        if (doTempOff) {
            // If temp in progress
            if (danaPump.isTempBasalInProgress) {
                aapsLogger.debug(LTag.PUMP, "setTempBasalAbsolute: Stopping temp basal (doTempOff)")
                return cancelTempBasal()
            }
            aapsLogger.debug(LTag.PUMP, "setTempBasalAbsolute: doTempOff OK")
            return pumpEnactResultProvider()
                .success(true)
                .enacted(false)
                .percent(100)
                .isPercent(true)
                .isTempCancel(true)
        }
        if (doLowTemp || doHighTemp) {
            // Check if some temp is already in progress
            if (danaPump.isTempBasalInProgress) {
                aapsLogger.debug(LTag.PUMP, "setTempBasalAbsolute: currently running")
                // Correct basal already set ?
                if (danaPump.tempBasalPercent == percentRate && danaPump.tempBasalRemainingMin > 4) {
                    if (!enforceNew) {
                        aapsLogger.debug(LTag.PUMP, "setTempBasalAbsolute: Correct temp basal already set (doLowTemp || doHighTemp)")
                        return pumpEnactResultProvider()
                            .success(true)
                            .percent(percentRate)
                            .enacted(false)
                            .duration(danaPump.tempBasalRemainingMin)
                            .isPercent(true)
                            .isTempCancel(false)
                    }
                }
            }
            temporaryBasalStorage.add(PumpSync.PumpState.TemporaryBasal(dateUtil.now(), T.mins(durationInMinutes.toLong()).msecs(), percentRate.toDouble(), false, tbrType, 0L, 0L))
            aapsLogger.debug(LTag.PUMP, "setTempBasalAbsolute: Setting temp basal $percentRate% for $durationInMinutes minutes (doLowTemp || doHighTemp)")
            val result = if (percentRate == 0 && durationInMinutes > 30) {
                setTempBasalPercent(percentRate, durationInMinutes, enforceNew, tbrType)
            } else {
                // use special APS temp basal call ... 100+/15min .... 100-/30min
                setHighTempBasalPercent(percentRate)
            }
            if (!result.success) {
                aapsLogger.error("setTempBasalAbsolute: Failed to set high temp basal")
                return result
            }
            aapsLogger.debug(LTag.PUMP, "setTempBasalAbsolute: high temp basal set ok")
            return result
        }
        // We should never end here
        aapsLogger.error("setTempBasalAbsolute: Internal error")
        return pumpEnactResultProvider()
            .success(false)
            .comment("Internal error")
    }

    suspend fun setTempBasalPercent(percent: Int, durationInMinutes: Int, enforceNew: Boolean, tbrType: PumpSync.TemporaryBasalType): PumpEnactResult {
        var percent = percent
        val result = pumpEnactResultProvider()
        if (percent < 0) {
            result.isTempCancel = false
            result.enacted = false
            result.success = false
            result.comment = rh.gs(CoreUiStrings.invalid_input)
            aapsLogger.error("setTempBasalPercent: Invalid input")
            return result
        }
        if (percent > pumpDescription().maxTempPercent) percent = pumpDescription().maxTempPercent
        if (danaPump.isTempBasalInProgress && danaPump.tempBasalPercent == percent && danaPump.tempBasalRemainingMin > 4 && !enforceNew) {
            result.enacted = false
            result.success = true
            result.isTempCancel = false
            result.comment = rh.gs(CoreUiStrings.ok)
            result.duration = danaPump.tempBasalRemainingMin
            result.percent = danaPump.tempBasalPercent
            result.isPercent = true
            aapsLogger.debug(LTag.PUMP, "setTempBasalPercent: Correct value already set")
            return result
        }
        temporaryBasalStorage.add(PumpSync.PumpState.TemporaryBasal(dateUtil.now(), T.mins(durationInMinutes.toLong()).msecs(), percent.toDouble(), false, tbrType, 0L, 0L))
        val connectionOK: Boolean = if (durationInMinutes == 15 || durationInMinutes == 30) {
            driver()?.tempBasalShortDuration(percent, durationInMinutes) == true
        } else {
            val durationInHours = max(durationInMinutes / 60, 1)
            driver()?.tempBasal(percent, durationInHours) == true
        }
        if (connectionOK && danaPump.isTempBasalInProgress && danaPump.tempBasalPercent == percent) {
            result.enacted = true
            result.success = true
            result.comment = rh.gs(CoreUiStrings.ok)
            result.isTempCancel = false
            result.duration = danaPump.tempBasalRemainingMin
            result.percent = danaPump.tempBasalPercent
            result.isPercent = true
            aapsLogger.debug(LTag.PUMP, "setTempBasalPercent: OK")
            return result
        }
        result.enacted = false
        result.success = false
        result.comment = rh.gs(CoreUiStrings.temp_basal_delivery_error)
        aapsLogger.error("setTempBasalPercent: Failed to set temp basal. connectionOK: $connectionOK isTempBasalInProgress: ${danaPump.isTempBasalInProgress} tempBasalPercent: ${danaPump.tempBasalPercent}")
        return result
    }

    private suspend fun setHighTempBasalPercent(percent: Int): PumpEnactResult {
        val result = pumpEnactResultProvider()
        val connectionOK = driver()?.highTempBasal(percent) == true
        if (connectionOK && danaPump.isTempBasalInProgress && danaPump.tempBasalPercent == percent) {
            result.enacted = true
            result.success = true
            result.comment = rh.gs(CoreUiStrings.ok)
            result.isTempCancel = false
            result.duration = danaPump.tempBasalRemainingMin
            result.percent = danaPump.tempBasalPercent
            result.isPercent = true
            aapsLogger.debug(LTag.PUMP, "setHighTempBasalPercent: OK")
            return result
        }
        result.enacted = false
        result.success = false
        result.comment = rh.gs(DanaStrings.danar_valuenotsetproperly)
        aapsLogger.error("setHighTempBasalPercent: Failed to set temp basal. connectionOK: $connectionOK isTempBasalInProgress: ${danaPump.isTempBasalInProgress} tempBasalPercent: ${danaPump.tempBasalPercent}")
        return result
    }

    suspend fun cancelTempBasal(): PumpEnactResult {
        if (danaPump.isTempBasalInProgress) {
            aapsLogger.debug(LTag.PUMP, "cancelRealTempBasal: Failed")
            driver()?.tempBasalStop()
            return pumpEnactResultProvider()
                .success(!danaPump.isTempBasalInProgress)
                .enacted(true)
                .isTempCancel(true)
                .comment(CoreUiStrings.canceling_tbr_failed)
        } else {
            aapsLogger.debug(LTag.PUMP, "cancelRealTempBasal: OK")
            return pumpEnactResultProvider()
                .success(true)
                .enacted(false)
                .isTempCancel(true)
                .comment(CoreUiStrings.ok)
        }
    }
}
