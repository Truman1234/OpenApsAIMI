package app.aaps.pump.danars.services

import app.aaps.core.data.configuration.Constants
import app.aaps.core.data.time.T
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.pump.Pump
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpSuspendSync
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.Command
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventInitializationChanged
import app.aaps.core.interfaces.rx.events.EventProfileChangeRequested
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.ui.CoreUiStrings
import app.aaps.pump.dana.DanaPump
import app.aaps.pump.dana.DanaStrings
import app.aaps.pump.dana.comm.RecordTypes
import app.aaps.pump.dana.events.EventDanaRNewStatus
import app.aaps.pump.danars.comm.DanaRSPacketAPSHistoryEvents
import app.aaps.pump.danars.comm.DanaRSPacketBasalGetBasalRate
import app.aaps.pump.danars.comm.DanaRSPacketBasalGetProfileNumber
import app.aaps.pump.danars.comm.DanaRSPacketBolusGet24CIRCFArray
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetBolusOption
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetCIRCFArray
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetCalculationInformation
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetStepBolusInformation
import app.aaps.pump.danars.comm.DanaRSPacketEtcKeepConnection
import app.aaps.pump.danars.comm.DanaRSPacketGeneralGetPumpCheck
import app.aaps.pump.danars.comm.DanaRSPacketGeneralGetShippingInformation
import app.aaps.pump.danars.comm.DanaRSPacketGeneralInitialScreenInformation
import app.aaps.pump.danars.comm.DanaRSPacketGeneralSetHistoryUploadMode
import app.aaps.pump.danars.comm.DanaRSPacketHistory
import app.aaps.pump.danars.comm.DanaRSPacketHistoryAlarm
import app.aaps.pump.danars.comm.DanaRSPacketHistoryBasal
import app.aaps.pump.danars.comm.DanaRSPacketHistoryBloodGlucose
import app.aaps.pump.danars.comm.DanaRSPacketHistoryBolus
import app.aaps.pump.danars.comm.DanaRSPacketHistoryCarbohydrate
import app.aaps.pump.danars.comm.DanaRSPacketHistoryDaily
import app.aaps.pump.danars.comm.DanaRSPacketHistoryPrime
import app.aaps.pump.danars.comm.DanaRSPacketHistoryRefill
import app.aaps.pump.danars.comm.DanaRSPacketHistorySuspend
import app.aaps.pump.danars.comm.DanaRSPacketOptionGetPumpTime
import app.aaps.pump.danars.comm.DanaRSPacketOptionGetPumpUTCAndTimeZone
import app.aaps.pump.danars.comm.DanaRSPacketOptionGetUserOption
import app.aaps.pump.danars.comm.DanaRSPacketOptionSetPumpTime
import app.aaps.pump.danars.comm.DanaRSPacketOptionSetPumpUTCAndTimeZone
import app.aaps.pump.danars.comm.DanaRSPacketOptionSetUserOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.offsetAt
import kotlin.math.abs
import kotlin.math.min
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * Reads the status and the history of a Dana RS / Dana-i pump. It never gives insulin.
 *
 * This is the reading part of the Android `DanaRSService`, moved here so Android and iOS run the same
 * steps in the same order: [readPumpStatus] (with the clock check), [loadEvents] (the pump history that
 * AAPS builds its treatments from), [setUserSettings] and [loadHistory] (for the history browser).
 *
 * The platform gives the connection ([link]) and the pump plugin ([pump]).
 */
class DanaRsStatusReader(
    private val aapsLogger: AAPSLogger,
    private val rxBus: RxBus,
    private val rh: TextResolver,
    private val dateUtil: DateUtil,
    private val danaPump: DanaPump,
    private val pumpSync: PumpSync,
    private val commandQueue: CommandQueue,
    private val uiInteraction: UiInteraction,
    private val notificationManager: NotificationManager,
    private val pumpEnactResultProvider: () -> PumpEnactResult,
    private val link: DanaRsLink,
    private val pump: Pump,
    private val packets: Packets,
    /** Null where the history browser is not built yet (iOS): then [loadHistory] fails */
    private val historyPackets: HistoryPackets?
) {

    /** The packets this class sends. Each call gives a new packet. */
    class Packets(
        val etcKeepConnection: () -> DanaRSPacketEtcKeepConnection,
        val generalGetShippingInformation: () -> DanaRSPacketGeneralGetShippingInformation,
        val generalGetPumpCheck: () -> DanaRSPacketGeneralGetPumpCheck,
        val basalGetProfileNumber: () -> DanaRSPacketBasalGetProfileNumber,
        val bolusGetBolusOption: () -> DanaRSPacketBolusGetBolusOption,
        val basalGetBasalRate: () -> DanaRSPacketBasalGetBasalRate,
        val bolusGetCalculationInformation: () -> DanaRSPacketBolusGetCalculationInformation,
        val bolusGet24CIRCFArray: () -> DanaRSPacketBolusGet24CIRCFArray,
        val bolusGetCIRCFArray: () -> DanaRSPacketBolusGetCIRCFArray,
        val optionGetUserOption: () -> DanaRSPacketOptionGetUserOption,
        val generalInitialScreenInformation: () -> DanaRSPacketGeneralInitialScreenInformation,
        val bolusGetStepBolusInformation: () -> DanaRSPacketBolusGetStepBolusInformation,
        val optionGetPumpTime: () -> DanaRSPacketOptionGetPumpTime,
        val optionGetPumpUTCAndTimeZone: () -> DanaRSPacketOptionGetPumpUTCAndTimeZone,
        val optionSetPumpTime: () -> DanaRSPacketOptionSetPumpTime,
        val optionSetPumpUTCAndTimeZone: () -> DanaRSPacketOptionSetPumpUTCAndTimeZone,
        val optionSetUserOption: () -> DanaRSPacketOptionSetUserOption,
        val apsHistoryEvents: () -> DanaRSPacketAPSHistoryEvents
    )

    /** The packets of the history browser. They store what they read in `DanaHistoryRecordStore`. */
    class HistoryPackets(
        val generalSetHistoryUploadMode: () -> DanaRSPacketGeneralSetHistoryUploadMode,
        val historyAlarm: () -> DanaRSPacketHistoryAlarm,
        val historyBasal: () -> DanaRSPacketHistoryBasal,
        val historyBloodGlucose: () -> DanaRSPacketHistoryBloodGlucose,
        val historyBolus: () -> DanaRSPacketHistoryBolus,
        val historyCarbohydrate: () -> DanaRSPacketHistoryCarbohydrate,
        val historyDaily: () -> DanaRSPacketHistoryDaily,
        val historyPrime: () -> DanaRSPacketHistoryPrime,
        val historyRefill: () -> DanaRSPacketHistoryRefill,
        val historySuspend: () -> DanaRSPacketHistorySuspend
    )

    private var lastApproachingDailyLimit: Long = 0

    /** The wall clock. The pump clock is compared with it, as `System.currentTimeMillis()` was on Android. */
    private fun wallClock(): Long = Clock.System.now().toEpochMilliseconds()

    /**
     * Waits in real time, also inside a test with virtual time: the pump (or the emulator) answers in real time.
     * This replaces `SystemClock.sleep` of the Android service.
     */
    private suspend fun pause(ms: Long) = withContext(Dispatchers.Default) { delay(ms) }

    suspend fun readPumpStatus() {
        try {
            rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.gettingpumpsettings)))
            link.sendMessage(packets.etcKeepConnection()) // test encryption for v3 & BLE
            if (!link.isConnected) return
            link.sendMessage(packets.generalGetShippingInformation()) // serial no
            link.sendMessage(packets.generalGetPumpCheck()) // firmware
            link.sendMessage(packets.basalGetProfileNumber())
            link.sendMessage(packets.bolusGetBolusOption()) // isExtendedEnabled
            link.sendMessage(packets.basalGetBasalRate()) // basal profile, basalStep, maxBasal
            link.sendMessage(packets.bolusGetCalculationInformation()) // target
            if (danaPump.profile24) link.sendMessage(packets.bolusGet24CIRCFArray())
            else link.sendMessage(packets.bolusGetCIRCFArray())
            link.sendMessage(packets.optionGetUserOption()) // Getting user options
            rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.gettingpumpstatus)))
            link.sendMessage(packets.generalInitialScreenInformation())
            rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.gettingbolusstatus)))
            link.sendMessage(packets.bolusGetStepBolusInformation()) // last bolus, bolusStep, maxBolus
            danaPump.lastConnection = wallClock()
            val profile = pumpSync.expectedPumpState().profile
            if (profile != null && abs(danaPump.currentBasal - profile.getBasal()) >= pump.pumpDescription.basalStep) {
                rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.gettingpumpsettings)))
                if (!pump.isThisProfileSet(profile) && !commandQueue.isRunning(Command.CommandType.BASAL_PROFILE)) {
                    rxBus.send(EventProfileChangeRequested())
                }
            }
            rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.gettingpumptime)))
            readPumpTime()
            var timeDiff = (danaPump.pumpTime - wallClock()) / 1000L
            if (danaPump.pumpTime == 0L) {
                // initial handshake was not successful
                // de-initialize pump
                danaPump.reset()
                rxBus.send(EventDanaRNewStatus())
                rxBus.send(EventInitializationChanged())
                return
            }
            aapsLogger.debug(LTag.PUMPCOMM, "Pump time difference: $timeDiff seconds")
            // offset of the phone time zone in whole hours, as the pump takes it
            val offset = TimeZone.currentSystemDefault().offsetAt(Instant.fromEpochMilliseconds(wallClock())).totalSeconds / 3600
            if (link.isConnected && (abs(timeDiff) > 3 || danaPump.usingUTC && offset != danaPump.zoneOffset)) {
                if (abs(timeDiff) > 60 * 60 * 1.5) {
                    aapsLogger.debug(LTag.PUMPCOMM, "Pump time difference: $timeDiff seconds - large difference")
                    //If time-diff is very large, warn user until we can synchronize history readings properly
                    uiInteraction.runAlarm(rh.gs(DanaStrings.largetimediff), rh.gs(DanaStrings.largetimedifftitle), AlarmSound.ERROR)

                    //de-initialize pump
                    danaPump.reset()
                    rxBus.send(EventDanaRNewStatus())
                    rxBus.send(EventInitializationChanged())
                    return
                } else {
                    when {
                        danaPump.usingUTC      -> {
                            link.sendMessage(packets.optionSetPumpUTCAndTimeZone().with(dateUtil.now(), offset))
                        }

                        danaPump.protocol >= 5 -> { // can set seconds
                            link.sendMessage(packets.optionSetPumpTime().with(dateUtil.now()))
                        }

                        else                   -> {
                            waitForWholeMinute() // Dana can set only whole minute
                            // add 10sec to be sure we are over minute (will be cut off anyway)
                            link.sendMessage(packets.optionSetPumpTime().with(dateUtil.now() + T.secs(10).msecs()))
                        }
                    }
                    readPumpTime()
                    timeDiff = (danaPump.pumpTime - wallClock()) / 1000L
                    aapsLogger.debug(LTag.PUMPCOMM, "Pump time difference: $timeDiff seconds")
                }
            }
            rxBus.send(EventPumpStatusChanged(rh.gs(CoreUiStrings.reading_pump_history)))
            // The history has the exact times of a stop of the pump; the status only ends what the history did not
            if (loadEvents().success)
                PumpSuspendSync.followStatus(pumpSync, aapsLogger, danaPump.pumpSuspended, dateUtil.now(), danaPump.pumpType(), danaPump.serialNumber)
            // RS doesn't provide exact timestamp = rely on history
            val expectedState = pumpSync.expectedPumpState()
            danaPump.fromExtendedBolus(expectedState.extendedBolus)
            danaPump.fromTemporaryBasal(expectedState.temporaryBasal)
            rxBus.send(EventDanaRNewStatus())
            rxBus.send(EventInitializationChanged())
            if (danaPump.dailyTotalUnits > danaPump.maxDailyTotalUnits * Constants.DAILY_RESERVOIR_LIMIT_WARNING) {
                aapsLogger.debug(LTag.PUMPCOMM, "Approaching daily limit: " + danaPump.dailyTotalUnits + "/" + danaPump.maxDailyTotalUnits)
                if (wallClock() > lastApproachingDailyLimit + 30 * 60 * 1000) {
                    notificationManager.post(NotificationId.APPROACHING_DAILY_LIMIT, DanaStrings.approachingdailylimit)
                    pumpSync.insertAnnouncement(
                        rh.gs(
                            InterfacesStrings.confirmation_line,
                            rh.gs(DanaStrings.approachingdailylimit),
                            rh.gs(InterfacesStrings.values_with_slash, danaPump.dailyTotalUnits.toString(), rh.gs(CoreUiStrings.units_format_insulin_int, danaPump.maxDailyTotalUnits))
                        ),
                        null,
                        danaPump.pumpType(),
                        danaPump.serialNumber
                    )
                    lastApproachingDailyLimit = wallClock()
                }
            }
        } catch (e: Exception) {
            aapsLogger.error(LTag.PUMPCOMM, "Unhandled exception", e)
        }
        aapsLogger.debug(LTag.PUMPCOMM, "Pump status loaded")
    }

    private suspend fun readPumpTime() {
        if (danaPump.usingUTC) link.sendMessage(packets.optionGetPumpUTCAndTimeZone())
        else link.sendMessage(packets.optionGetPumpTime())
    }

    suspend fun loadEvents(): PumpEnactResult {
        if (!pump.isInitialized()) {
            val result = pumpEnactResultProvider().success(false)
            result.comment = "pump not initialized"
            return result
        }
        pause(1000)
        val msg = packets.apsHistoryEvents().with(danaPump.readHistoryFrom)
        aapsLogger.debug(LTag.PUMPCOMM, "Loading event history from: " + dateUtil.dateAndTimeString(danaPump.readHistoryFrom))
        link.sendMessage(msg)
        val startWait = TimeSource.Monotonic.markNow()
        while (!danaPump.historyDoneReceived && link.isConnected) {
            if (startWait.elapsedNow() > HISTORY_TIMEOUT) {
                aapsLogger.error(LTag.PUMPCOMM, "Timeout waiting for history events")
                break
            }
            pause(100)
        }
        danaPump.readHistoryFrom = if (danaPump.lastEventTimeLoaded != 0L) danaPump.lastEventTimeLoaded - T.mins(1).msecs() else 0
        aapsLogger.debug(LTag.PUMPCOMM, "Events loaded")
        rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.gettingpumpstatus)))
        link.sendMessage(packets.generalInitialScreenInformation())
        danaPump.lastConnection = wallClock()
        return pumpEnactResultProvider().success(msg.success())
    }

    suspend fun setUserSettings(): PumpEnactResult {
        val message = packets.optionSetUserOption()
        link.sendMessage(message)
        val done = message.success()
        if (done) message.written?.let { danaPump.userOptionsWritten(it) }
        return pumpEnactResultProvider().success(done)
    }

    suspend fun loadHistory(type: Byte): PumpEnactResult {
        val result = pumpEnactResultProvider()
        val history = historyPackets ?: return result.success(false).comment("History not available on this platform yet")
        if (!link.isConnected) return result
        val msg: DanaRSPacketHistory? = when (type) {
            RecordTypes.RECORD_TYPE_ALARM     -> history.historyAlarm()
            RecordTypes.RECORD_TYPE_PRIME     -> history.historyPrime()
            RecordTypes.RECORD_TYPE_BASALHOUR -> history.historyBasal()
            RecordTypes.RECORD_TYPE_BOLUS     -> history.historyBolus()
            RecordTypes.RECORD_TYPE_CARBO     -> history.historyCarbohydrate()
            RecordTypes.RECORD_TYPE_DAILY     -> history.historyDaily()
            RecordTypes.RECORD_TYPE_GLUCOSE   -> history.historyBloodGlucose()
            RecordTypes.RECORD_TYPE_REFILL    -> history.historyRefill()
            RecordTypes.RECORD_TYPE_SUSPEND   -> history.historySuspend()
            else                              -> null
        }
        if (msg != null) {
            link.sendMessage(history.generalSetHistoryUploadMode().with(1))
            pause(200)
            link.sendMessage(msg)
            val startWait = TimeSource.Monotonic.markNow()
            while (!msg.done && link.isConnected) {
                if (startWait.elapsedNow() > HISTORY_TIMEOUT) {
                    aapsLogger.error(LTag.PUMPCOMM, "Timeout waiting for history done")
                    break
                }
                pause(100)
            }
            pause(200)
            link.sendMessage(history.generalSetHistoryUploadMode().with(0))
        }
        result.success = msg?.success() == true
        return result
    }

    private suspend fun waitForWholeMinute() {
        while (true) {
            val time = dateUtil.now()
            val timeToWholeMinute = 60000 - time % 60000
            if (timeToWholeMinute !in 300..59800) break
            rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.waitingfortimesynchronization, (timeToWholeMinute / 1000).toInt())))
            pause(min(timeToWholeMinute, 100))
        }
    }

    companion object {

        /** How long to wait for the end of a history download */
        private val HISTORY_TIMEOUT = 5.minutes
    }
}
