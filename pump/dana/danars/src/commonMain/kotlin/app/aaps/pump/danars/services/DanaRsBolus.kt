package app.aaps.pump.danars.services

import app.aaps.core.data.model.BS
import app.aaps.core.data.pump.defs.PumpDescription
import app.aaps.core.data.time.T
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.DetailedBolusInfo
import app.aaps.core.interfaces.pump.DetailedBolusInfoStorage
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.TextRef.Companion.withArgs
import app.aaps.core.ui.CoreUiStrings
import app.aaps.pump.dana.DanaPump
import app.aaps.pump.dana.DanaStrings
import app.aaps.pump.dana.keys.DanaIntKey
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetStepBolusInformation
import app.aaps.pump.danars.comm.DanaRSPacketBolusSetStepBolusStart
import app.aaps.pump.danars.comm.DanaRSPacketBolusSetStepBolusStop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min
import kotlin.time.Clock

/** The bolus commands that talk to the pump. [DanaRsBolusCommands] is the shared implementation. */
interface DanaRsBolusDriver {

    /** Gives the bolus and waits until it ended. True when the pump took it and the connection held. */
    suspend fun bolus(detailedBolusInfo: DetailedBolusInfo): Boolean

    /** Stops a running bolus. Waits at most 10 s for the pump to confirm the stop. */
    suspend fun bolusStop()
}

/** Seconds the pump takes for 1 U at the bolus speed setting ([DanaIntKey.BolusSpeed]: 0, 1 or 2) */
fun danaBolusSecondsPerUnit(preferencesSpeed: Int): Int = when (preferencesSpeed) {
    1    -> 30
    2    -> 60
    else -> 12
}

/**
 * Gives a bolus on a Dana RS / Dana-i and follows it until it ended.
 *
 * This is the bolus part of the Android `DanaRSService`, moved here so Android and iOS run the same
 * steps. The pump reports the progress with notify packets ([DanaPump.bolusDone],
 * [DanaPump.bolusProgressLastTimeStamp]), which the connection handles while this code waits.
 * After the bolus the history is read through [commandQueue], so the bolus gets into the database.
 */
class DanaRsBolusCommands(
    private val aapsLogger: AAPSLogger,
    private val rxBus: RxBus,
    private val rh: TextResolver,
    private val dateUtil: DateUtil,
    private val preferences: Preferences,
    private val danaPump: DanaPump,
    private val bolusProgressData: BolusProgressData,
    private val detailedBolusInfoStorage: DetailedBolusInfoStorage,
    private val commandQueue: () -> CommandQueue,
    private val link: DanaRsLink,
    /** Lives longer than the bolus: the history reading after the bolus runs here */
    private val scope: CoroutineScope,
    private val packets: Packets
) : DanaRsBolusDriver {

    /** The packets this class sends. Each call gives a new packet. */
    class Packets(
        val bolusSetStepBolusStart: () -> DanaRSPacketBolusSetStepBolusStart,
        val bolusSetStepBolusStop: () -> DanaRSPacketBolusSetStepBolusStop,
        val bolusGetStepBolusInformation: () -> DanaRSPacketBolusGetStepBolusInformation
    )

    /** The wall clock, as `System.currentTimeMillis()` was on Android */
    private fun wallClock(): Long = Clock.System.now().toEpochMilliseconds()

    /**
     * Waits in real time, also inside a test with virtual time: the pump (or the emulator) answers in real time.
     * Replaces `SystemClock.sleep` of the Android service.
     */
    private suspend fun pause(ms: Long) = withContext(Dispatchers.Default) { delay(ms) }

    override suspend fun bolus(detailedBolusInfo: DetailedBolusInfo): Boolean {
        if (!link.isConnected) return false
        if (bolusProgressData.isStopPressed) return false
        rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.startingbolus)))
        val preferencesSpeed = preferences.get(DanaIntKey.BolusSpeed)
        danaPump.bolusDone = false
        danaPump.bolusingDetailedBolusInfo = detailedBolusInfo
        danaPump.bolusStopped = false
        danaPump.bolusStopForced = false
        danaPump.bolusProgressLastTimeStamp = dateUtil.now()
        val start = packets.bolusSetStepBolusStart().with(detailedBolusInfo.insulin, preferencesSpeed, algorithm = detailedBolusInfo.bolusType == BS.Type.SMB)
        val bolusStart = dateUtil.now()
        var connectionBroken = false
        if (detailedBolusInfo.insulin > 0) {
            if (!danaPump.bolusStopped) {
                link.sendMessage(start)
            } else {
                return false
            }
            while (!danaPump.bolusStopped && !start.failed && !danaPump.bolusDone && !connectionBroken) {
                pause(100)
                if (wallClock() - danaPump.bolusProgressLastTimeStamp > NO_PROGRESS_TIMEOUT) { // no status for 15 s: the connection is broken
                    connectionBroken = true
                    aapsLogger.debug(LTag.PUMPCOMM, "Communication stopped")
                    link.disconnect("Communication stopped")
                }
            }
        }
        danaPump.bolusingDetailedBolusInfo = null
        // The pump answers a stop before it ends the bolus: a real Dana-i gave one more step, then DELIVERY_COMPLETE
        if (danaPump.bolusStopped && !danaPump.bolusDone && !start.failed && !connectionBroken) {
            val giveUpAt = dateUtil.now() + BOLUS_END_AFTER_STOP
            while (!danaPump.bolusDone && link.isConnected && dateUtil.now() < giveUpAt) pause(100)
        }
        // We saw the bolus end (delivered or stopped), so now is the time the pump writes to the BOLUS record
        if ((danaPump.bolusDone || danaPump.bolusStopped) && !start.failed && !connectionBroken)
            updateStoredBolusTime(detailedBolusInfo, dateUtil.now())
        val bolusDurationInMSec = (detailedBolusInfo.insulin * danaBolusSecondsPerUnit(preferencesSpeed) * 1000).toLong()
        // A bolus whose end the pump reported gives no more insulin: wait only a moment for its history record. Only a
        // bolus whose end was not seen waits until the whole amount must have been given.
        val expectedEnd =
            if (danaPump.bolusDone) min(bolusStart + bolusDurationInMSec + 2000, dateUtil.now() + 2000)
            else bolusStart + bolusDurationInMSec + 2000
        while (wallClock() < expectedEnd) {
            val waitTime = expectedEnd - wallClock()
            bolusProgressData.updateProgress(
                bolusProgressData.state.value?.percent ?: 0,
                DanaStrings.waitingforestimatedbolusend.withArgs((waitTime / 1000).toInt()),
                bolusProgressData.state.value?.delivered ?: PumpInsulin(0.0)
            )
            pause(1000)
        }
        // do not call loadEvents() directly, reconnection may be needed
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            commandQueue().loadEvents()
            // reread bolus status
            rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.gettingbolusstatus)))
            link.sendMessage(packets.bolusGetStepBolusInformation()) // last bolus
            bolusProgressData.updateProgress(100, InterfacesStrings.disconnecting, bolusProgressData.state.value?.delivered ?: PumpInsulin(0.0))
            rxBus.send(EventPumpStatusChanged(EventPumpStatusChanged.Status.DISCONNECTING))
        }
        return !start.failed && !connectionBroken
    }

    /**
     * The bolus logic stores the bolus info with the estimated end time, because the pump writes the BOLUS
     * record at the end of the bolus. A stopped bolus ends earlier. Then the history reading did not find
     * the stored info (it looks only 1 minute around the record time), and the bolus type and the link to
     * the bolus wizard were lost.
     */
    fun updateStoredBolusTime(detailedBolusInfo: DetailedBolusInfo, endTime: Long) {
        // Finding removes the stored record, a copy with the real end time is stored again
        val stored = detailedBolusInfoStorage.findDetailedBolusInfo(detailedBolusInfo.timestamp, detailedBolusInfo.insulin) ?: return
        if (abs(stored.timestamp - endTime) > T.secs(1).msecs())
            aapsLogger.debug(LTag.PUMPCOMM, "Bolus ended at ${dateUtil.dateAndTimeAndSecondsString(endTime)}, estimated ${dateUtil.dateAndTimeAndSecondsString(stored.timestamp)}")
        detailedBolusInfoStorage.add(stored.copy().also { it.timestamp = endTime })
    }

    override suspend fun bolusStop() {
        aapsLogger.debug(LTag.PUMPCOMM, "bolusStop >>>>> @${bolusProgressData.state.value?.delivered?.cU ?: 0.0}")
        val stop = packets.bolusSetStepBolusStop()
        danaPump.bolusStopForced = true
        if (link.isConnected) {
            link.sendMessage(stop)
            // Bound the retries: re-check the connection each iteration and cap at 10s so a lost stop
            // ack or a link drop mid-stop can't spin forever.
            val giveUpAt = wallClock() + STOP_TIMEOUT
            while (!danaPump.bolusStopped && link.isConnected && wallClock() < giveUpAt) {
                link.sendMessage(stop)
                pause(200)
            }
            if (!danaPump.bolusStopped) {
                aapsLogger.warn(LTag.PUMPCOMM, "bolusStop: no stop confirmation (connected=${link.isConnected}) — forcing stopped after timeout")
                danaPump.bolusStopped = true
            }
        } else {
            danaPump.bolusStopped = true
        }
    }

    companion object {

        /** How long the pump may take to end a bolus after it answered the stop. A real Dana-i took about 0.6 s. */
        const val BOLUS_END_AFTER_STOP = 5000L

        /** No progress from the pump for this long during a bolus means the connection is broken */
        private const val NO_PROGRESS_TIMEOUT = 15 * 1000L

        /** The longest time [bolusStop] sends the stop */
        private const val STOP_TIMEOUT = 10 * 1000L
    }
}

/**
 * The bolus decisions of the Dana RS / Dana-i pump plugin: the stored bolus info, the result for AAPS and
 * the error text. Moved here from the Android `DanaRSPlugin` so the iOS pump makes the same decisions.
 *
 * @param driver gives the bolus. Null when no connection to the pump exists (on Android: no bound service).
 */
class DanaRsBolusLogic(
    private val aapsLogger: AAPSLogger,
    private val rh: TextResolver,
    private val dateUtil: DateUtil,
    private val preferences: Preferences,
    private val danaPump: DanaPump,
    private val detailedBolusInfoStorage: DetailedBolusInfoStorage,
    private val bolusProgressData: BolusProgressData,
    private val pumpEnactResultProvider: () -> PumpEnactResult,
    private val pumpDescription: () -> PumpDescription,
    private val driver: () -> DanaRsBolusDriver?
) {

    suspend fun deliverTreatment(detailedBolusInfo: DetailedBolusInfo): PumpEnactResult {
        // Insulin value must be greater than 0
        require(detailedBolusInfo.carbs == 0.0) { detailedBolusInfo.toString() }
        require(detailedBolusInfo.insulin > 0) { detailedBolusInfo.toString() }

        // Already constrained in IU (queue) and in cU (PumpWithConcentration boundary); no re-apply here.
        val speed = danaBolusSecondsPerUnit(preferences.get(DanaIntKey.BolusSpeed))
        // RS stores end time for bolus, we need to adjust time
        // default delivery speed is 12 sec/U
        detailedBolusInfo.timestamp = dateUtil.now() + (speed * detailedBolusInfo.insulin * 1000).toLong()
        detailedBolusInfoStorage.add(detailedBolusInfo) // will be picked up on reading history
        var connectionOK = false
        if (detailedBolusInfo.insulin > 0) connectionOK = driver()?.bolus(detailedBolusInfo) == true
        val result = pumpEnactResultProvider()
        val delivered = bolusProgressData.state.value?.delivered ?: PumpInsulin(0.0)
        result.success = connectionOK && (abs(detailedBolusInfo.insulin - delivered.cU) < pumpDescription().bolusStep || danaPump.bolusStopped)
        // Enacted = the pump really gave insulin. A stopped bolus can be a success with nothing given,
        // so it needs delivered > 0 too.
        result.enacted = result.success && delivered.cU > 0
        result.bolusDelivered = delivered.cU
        if (!result.success) {
            val error = bolusStartErrorText(danaPump.bolusStartErrorCode)
            result.comment = rh.gs(DanaStrings.boluserrorcode, detailedBolusInfo.insulin, delivered.cU, error)
        } else result.comment = rh.gs(CoreUiStrings.ok)
        aapsLogger.debug(LTag.PUMP, "deliverTreatment: OK. Asked: " + detailedBolusInfo.insulin + " Delivered: " + result.bolusDelivered)
        return result
    }

    /** Stops a running bolus. Without a connection there is nothing to stop. */
    suspend fun stopBolusDelivering() {
        driver()?.bolusStop()
    }

    /**
     * Text for the error of step bolus start (0x4A).
     * Older pumps send one error value. Dana-i2 sends 2 bytes of flags. More than one flag can be set,
     * then the first one in this list is shown.
     */
    fun bolusStartErrorText(code: Int): String =
        if (danaPump.isDanaI2)
            when {
                code and 0x0001 != 0 -> rh.gs(CoreUiStrings.pump_suspended)
                code and 0x0002 != 0 -> rh.gs(DanaStrings.dailymax)
                code and 0x0004 != 0 -> rh.gs(DanaStrings.danar_disablebolusblock)
                code and 0x0008 != 0 -> rh.gs(CoreUiStrings.pump_busy)
                code and 0x0010 != 0 -> rh.gs(DanaStrings.danai2_bolus_error_no_prime)
                code and 0x0020 != 0 -> rh.gs(DanaStrings.commanderror)
                code and 0x0040 != 0 -> rh.gs(DanaStrings.speederror)
                code and 0x0080 != 0 -> rh.gs(DanaStrings.insulinlimitviolation)
                code and 0x0100 != 0 -> rh.gs(DanaStrings.maxbolusviolation)
                code and 0x0200 != 0 -> rh.gs(DanaStrings.danai2_bolus_error_not_enough_insulin)
                code and 0x0400 != 0 -> rh.gs(DanaStrings.danai2_bolus_error_easy_sleep)
                else                 -> "0x" + code.toString(16).uppercase().padStart(4, '0')
            }
        else
            when (code) {
                0x10 -> rh.gs(DanaStrings.maxbolusviolation)
                0x20 -> rh.gs(DanaStrings.commanderror)
                0x40 -> rh.gs(DanaStrings.speederror)
                0x80 -> rh.gs(DanaStrings.insulinlimitviolation)
                else -> code.toString()
            }
}
