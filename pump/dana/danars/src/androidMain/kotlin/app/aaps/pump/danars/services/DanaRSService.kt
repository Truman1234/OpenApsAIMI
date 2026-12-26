package app.aaps.pump.danars.services

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import app.aaps.core.interfaces.di.ApplicationScope
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.DetailedBolusInfo
import app.aaps.core.interfaces.pump.DetailedBolusInfoStorage
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.collectResilient
import app.aaps.core.interfaces.rx.events.EventAppExit
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.objects.workflow.MetroService
import app.aaps.pump.dana.DanaPump
import app.aaps.pump.dana.R
import app.aaps.pump.danars.DanaRSPlugin
import app.aaps.pump.danars.comm.DanaRSPacket
import app.aaps.pump.danars.comm.DanaRSPacketAPSBasalSetTemporaryBasal
import app.aaps.pump.danars.comm.DanaRSPacketAPSHistoryEvents
import app.aaps.pump.danars.comm.DanaRSPacketAPSSetEventHistory
import app.aaps.pump.danars.comm.DanaRSPacketBasalGetBasalRate
import app.aaps.pump.danars.comm.DanaRSPacketBasalGetProfileNumber
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetCancelTemporaryBasal
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetProfileBasalRate
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetProfileNumber
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetTemporaryBasal
import app.aaps.pump.danars.comm.DanaRSPacketBolusGet24CIRCFArray
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetBolusOption
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetCIRCFArray
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetCalculationInformation
import app.aaps.pump.danars.comm.DanaRSPacketBolusGetStepBolusInformation
import app.aaps.pump.danars.comm.DanaRSPacketBolusSet24CIRCFArray
import app.aaps.pump.danars.comm.DanaRSPacketBolusSetExtendedBolus
import app.aaps.pump.danars.comm.DanaRSPacketBolusSetExtendedBolusCancel
import app.aaps.pump.danars.comm.DanaRSPacketBolusSetStepBolusStart
import app.aaps.pump.danars.comm.DanaRSPacketBolusSetStepBolusStop
import app.aaps.pump.danars.comm.DanaRSPacketEtcKeepConnection
import app.aaps.pump.danars.comm.DanaRSPacketGeneralGetPumpCheck
import app.aaps.pump.danars.comm.DanaRSPacketGeneralGetShippingInformation
import app.aaps.pump.danars.comm.DanaRSPacketGeneralInitialScreenInformation
import app.aaps.pump.danars.comm.DanaRSPacketGeneralSetHistoryUploadMode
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
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.math.abs

class DanaRSService : MetroService(), DanaRsTempBasalDriver, DanaRsProfileDriver {

    @Inject lateinit var aapsLogger: AAPSLogger
    @Inject lateinit var rxBus: RxBus
    @Inject lateinit var preferences: Preferences
    @Inject lateinit var rh: ResourceHelper
    @Inject lateinit var commandQueue: CommandQueue
    @Inject lateinit var context: Context
    @Inject lateinit var danaRSPlugin: DanaRSPlugin
    @Inject lateinit var danaPump: DanaPump
    @Inject lateinit var activePlugin: ActivePlugin
    @Inject lateinit var uiInteraction: UiInteraction
    @Inject lateinit var notificationManager: NotificationManager
    @Inject lateinit var bleComm: BLEComm
    @Inject lateinit var pumpSync: PumpSync
    @Inject lateinit var dateUtil: DateUtil
    @Inject lateinit var bolusProgressData: BolusProgressData
    @Inject lateinit var detailedBolusInfoStorage: DetailedBolusInfoStorage
    @Inject lateinit var pumpEnactResultProvider: () -> PumpEnactResult
    @Inject @ApplicationScope lateinit var appScope: CoroutineScope
    @Inject lateinit var danaRSPacketAPSBasalSetTemporaryBasal: () -> DanaRSPacketAPSBasalSetTemporaryBasal
    @Inject lateinit var danaRSPacketAPSHistoryEvents: () -> DanaRSPacketAPSHistoryEvents
    @Inject lateinit var danaRSPacketAPSSetEventHistory: () -> DanaRSPacketAPSSetEventHistory
    @Inject lateinit var danaRSPacketBasalGetBasalRate: () -> DanaRSPacketBasalGetBasalRate
    @Inject lateinit var danaRSPacketBasalGetProfileNumber: () -> DanaRSPacketBasalGetProfileNumber
    @Inject lateinit var danaRSPacketBasalSetCancelTemporaryBasal: () -> DanaRSPacketBasalSetCancelTemporaryBasal
    @Inject lateinit var danaRSPacketBasalSetProfileBasalRate: () -> DanaRSPacketBasalSetProfileBasalRate
    @Inject lateinit var danaRSPacketBasalSetProfileNumber: () -> DanaRSPacketBasalSetProfileNumber
    @Inject lateinit var danaRSPacketBasalSetTemporaryBasal: () -> DanaRSPacketBasalSetTemporaryBasal
    @Inject lateinit var danaRSPacketBolusGet24CIRCFArray: () -> DanaRSPacketBolusGet24CIRCFArray
    @Inject lateinit var danaRSPacketBolusGetBolusOption: () -> DanaRSPacketBolusGetBolusOption
    @Inject lateinit var danaRSPacketBolusGetCalculationInformation: () -> DanaRSPacketBolusGetCalculationInformation
    @Inject lateinit var danaRSPacketBolusGetCIRCFArray: () -> DanaRSPacketBolusGetCIRCFArray
    @Inject lateinit var danaRSPacketBolusGetStepBolusInformation: () -> DanaRSPacketBolusGetStepBolusInformation
    @Inject lateinit var danaRSPacketBolusSet24CIRCFArray: () -> DanaRSPacketBolusSet24CIRCFArray
    @Inject lateinit var danaRSPacketBolusSetExtendedBolus: () -> DanaRSPacketBolusSetExtendedBolus
    @Inject lateinit var danaRSPacketBolusSetExtendedBolusCancel: () -> DanaRSPacketBolusSetExtendedBolusCancel
    @Inject lateinit var danaRSPacketBolusSetStepBolusStart: () -> DanaRSPacketBolusSetStepBolusStart
    @Inject lateinit var danaRSPacketBolusSetStepBolusStop: () -> DanaRSPacketBolusSetStepBolusStop
    @Inject lateinit var danaRSPacketEtcKeepConnection: () -> DanaRSPacketEtcKeepConnection
    @Inject lateinit var danaRSPacketGeneralGetPumpCheck: () -> DanaRSPacketGeneralGetPumpCheck
    @Inject lateinit var danaRSPacketGeneralGetShippingInformation: () -> DanaRSPacketGeneralGetShippingInformation
    @Inject lateinit var danaRSPacketGeneralInitialScreenInformation: () -> DanaRSPacketGeneralInitialScreenInformation
    @Inject lateinit var danaRSPacketGeneralSetHistoryUploadMode: () -> DanaRSPacketGeneralSetHistoryUploadMode
    @Inject lateinit var danaRSPacketOptionGetPumpTime: () -> DanaRSPacketOptionGetPumpTime
    @Inject lateinit var danaRSPacketOptionGetPumpUTCAndTimeZone: () -> DanaRSPacketOptionGetPumpUTCAndTimeZone
    @Inject lateinit var danaRSPacketOptionGetUserOption: () -> DanaRSPacketOptionGetUserOption
    @Inject lateinit var danaRSPacketOptionSetPumpTime: () -> DanaRSPacketOptionSetPumpTime
    @Inject lateinit var danaRSPacketOptionSetPumpUTCAndTimeZone: () -> DanaRSPacketOptionSetPumpUTCAndTimeZone
    @Inject lateinit var danaRSPacketOptionSetUserOption: () -> DanaRSPacketOptionSetUserOption
    @Inject lateinit var danaRSPacketHistoryAlarm: () -> DanaRSPacketHistoryAlarm
    @Inject lateinit var danaRSPacketHistoryBasal: () -> DanaRSPacketHistoryBasal
    @Inject lateinit var danaRSPacketHistoryBloodGlucose: () -> DanaRSPacketHistoryBloodGlucose
    @Inject lateinit var danaRSPacketHistoryBolus: () -> DanaRSPacketHistoryBolus
    @Inject lateinit var danaRSPacketHistoryCarbohydrate: () -> DanaRSPacketHistoryCarbohydrate
    @Inject lateinit var danaRSPacketHistoryDaily: () -> DanaRSPacketHistoryDaily
    @Inject lateinit var danaRSPacketHistoryPrime: () -> DanaRSPacketHistoryPrime
    @Inject lateinit var danaRSPacketHistoryRefill: () -> DanaRSPacketHistoryRefill
    @Inject lateinit var danaRSPacketHistorySuspend: () -> DanaRSPacketHistorySuspend

    // Service lifetime. appScope above is the application scope and must not be cancelled here.
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mBinder: IBinder = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        // IO like the io scheduler used before, cancelled in onDestroy like the CompositeDisposable
        // was cleared. UNDISPATCHED because RxBus has no replay, so a scheduled collector could miss
        // an exit sent before it starts.
        rxBus.toFlow(EventAppExit::class)
            .collectResilient(scope, aapsLogger, LTag.PUMP, start = CoroutineStart.UNDISPATCHED) { stopSelf() }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    val isConnected: Boolean
        get() = bleComm.isConnected

    val isConnecting: Boolean
        get() = bleComm.isConnecting

    fun connect(from: String, address: String): Boolean {
        return bleComm.connect(from, address)
    }

    fun stopConnecting() {
        bleComm.stopConnecting()
    }

    fun disconnect(from: String) {
        bleComm.disconnect(from)
    }

    fun sendMessage(message: DanaRSPacket) {
        bleComm.sendMessage(message)
    }

    /** Sends over [bleComm]: the connection for the shared [DanaRsStatusReader] */
    private val link = object : DanaRsLink {
        override val isConnected: Boolean get() = bleComm.isConnected
        override suspend fun sendMessage(message: DanaRSPacket) = bleComm.sendMessage(message)
        override suspend fun disconnect(reason: String) = bleComm.disconnect(reason)
    }

    /**
     * Status, clock and history reading, shared with iOS. Built on first use, when all fields are injected.
     * The packet providers are read only when a packet is sent, like the fields of this service before.
     */
    private val statusReader by lazy {
        DanaRsStatusReader(
            aapsLogger = aapsLogger,
            rxBus = rxBus,
            rh = rh,
            dateUtil = dateUtil,
            danaPump = danaPump,
            pumpSync = pumpSync,
            commandQueue = commandQueue,
            uiInteraction = uiInteraction,
            notificationManager = notificationManager,
            pumpEnactResultProvider = pumpEnactResultProvider,
            link = link,
            pump = danaRSPlugin,
            packets = DanaRsStatusReader.Packets(
                etcKeepConnection = { danaRSPacketEtcKeepConnection() },
                generalGetShippingInformation = { danaRSPacketGeneralGetShippingInformation() },
                generalGetPumpCheck = { danaRSPacketGeneralGetPumpCheck() },
                basalGetProfileNumber = { danaRSPacketBasalGetProfileNumber() },
                bolusGetBolusOption = { danaRSPacketBolusGetBolusOption() },
                basalGetBasalRate = { danaRSPacketBasalGetBasalRate() },
                bolusGetCalculationInformation = { danaRSPacketBolusGetCalculationInformation() },
                bolusGet24CIRCFArray = { danaRSPacketBolusGet24CIRCFArray() },
                bolusGetCIRCFArray = { danaRSPacketBolusGetCIRCFArray() },
                optionGetUserOption = { danaRSPacketOptionGetUserOption() },
                generalInitialScreenInformation = { danaRSPacketGeneralInitialScreenInformation() },
                bolusGetStepBolusInformation = { danaRSPacketBolusGetStepBolusInformation() },
                optionGetPumpTime = { danaRSPacketOptionGetPumpTime() },
                optionGetPumpUTCAndTimeZone = { danaRSPacketOptionGetPumpUTCAndTimeZone() },
                optionSetPumpTime = { danaRSPacketOptionSetPumpTime() },
                optionSetPumpUTCAndTimeZone = { danaRSPacketOptionSetPumpUTCAndTimeZone() },
                optionSetUserOption = { danaRSPacketOptionSetUserOption() },
                apsHistoryEvents = { danaRSPacketAPSHistoryEvents() }
            ),
            historyPackets = DanaRsStatusReader.HistoryPackets(
                generalSetHistoryUploadMode = { danaRSPacketGeneralSetHistoryUploadMode() },
                historyAlarm = { danaRSPacketHistoryAlarm() },
                historyBasal = { danaRSPacketHistoryBasal() },
                historyBloodGlucose = { danaRSPacketHistoryBloodGlucose() },
                historyBolus = { danaRSPacketHistoryBolus() },
                historyCarbohydrate = { danaRSPacketHistoryCarbohydrate() },
                historyDaily = { danaRSPacketHistoryDaily() },
                historyPrime = { danaRSPacketHistoryPrime() },
                historyRefill = { danaRSPacketHistoryRefill() },
                historySuspend = { danaRSPacketHistorySuspend() }
            )
        )
    }

    override suspend fun readPumpStatus() = statusReader.readPumpStatus()

    // Blocking: the Dana interface of the plugin is not suspend. The command queue calls these on its own thread.
    fun loadEvents(): PumpEnactResult = runBlocking { statusReader.loadEvents() }

    fun setUserSettings(): PumpEnactResult = runBlocking { statusReader.setUserSettings() }

    fun loadHistory(type: Byte): PumpEnactResult = runBlocking { statusReader.loadHistory(type) }

    /** Bolus commands, shared with iOS. Built on first use, when all fields are injected. */
    private val bolusCommands by lazy {
        DanaRsBolusCommands(
            aapsLogger = aapsLogger,
            rxBus = rxBus,
            rh = rh,
            dateUtil = dateUtil,
            preferences = preferences,
            danaPump = danaPump,
            bolusProgressData = bolusProgressData,
            detailedBolusInfoStorage = detailedBolusInfoStorage,
            commandQueue = { commandQueue },
            link = link,
            scope = appScope,
            packets = DanaRsBolusCommands.Packets(
                bolusSetStepBolusStart = { danaRSPacketBolusSetStepBolusStart() },
                bolusSetStepBolusStop = { danaRSPacketBolusSetStepBolusStop() },
                bolusGetStepBolusInformation = { danaRSPacketBolusGetStepBolusInformation() }
            )
        )
    }

    // Blocking, as before: the plugin waits here until the bolus ended
    fun bolus(detailedBolusInfo: DetailedBolusInfo): Boolean = runBlocking { bolusCommands.bolus(detailedBolusInfo) }

    internal fun updateStoredBolusTime(detailedBolusInfo: DetailedBolusInfo, endTime: Long) =
        bolusCommands.updateStoredBolusTime(detailedBolusInfo, endTime)

    // Blocking, as before: waits at most 10 s for the pump to confirm the stop
    fun bolusStop() = runBlocking { bolusCommands.bolusStop() }

    /** Temp basal commands, shared with iOS. Built on first use, when all fields are injected. */
    private val tempBasalCommands by lazy {
        DanaRsTempBasalCommands(
            aapsLogger = aapsLogger,
            rxBus = rxBus,
            rh = rh,
            danaPump = danaPump,
            pumpSync = pumpSync,
            link = link,
            statusReader = statusReader,
            packets = DanaRsTempBasalCommands.Packets(
                generalInitialScreenInformation = { danaRSPacketGeneralInitialScreenInformation() },
                basalSetTemporaryBasal = { danaRSPacketBasalSetTemporaryBasal() },
                apsBasalSetTemporaryBasal = { danaRSPacketAPSBasalSetTemporaryBasal() },
                basalSetCancelTemporaryBasal = { danaRSPacketBasalSetCancelTemporaryBasal() }
            )
        )
    }

    private suspend fun loadEventsUntil(accepted: Boolean, isKnown: (PumpSync.PumpState) -> Boolean): PumpSync.PumpState =
        tempBasalCommands.loadEventsUntil(accepted, isKnown)

    override suspend fun tempBasal(percent: Int, durationInHours: Int): Boolean = tempBasalCommands.tempBasal(percent, durationInHours)

    override suspend fun highTempBasal(percent: Int): Boolean = tempBasalCommands.highTempBasal(percent)

    override suspend fun tempBasalShortDuration(percent: Int, durationInMinutes: Int): Boolean =
        tempBasalCommands.tempBasalShortDuration(percent, durationInMinutes)

    override suspend fun tempBasalStop(): Boolean = tempBasalCommands.tempBasalStop()

    suspend fun extendedBolus(insulin: Double, durationInHalfHours: Int): Boolean {
        if (!isConnected) return false
        rxBus.send(EventPumpStatusChanged(rh.gs(R.string.settingextendedbolus)))
        val msgExtended = danaRSPacketBolusSetExtendedBolus().with(insulin, durationInHalfHours)
        sendMessage(msgExtended)
        SystemClock.sleep(200)
        val eb = loadEventsUntil(msgExtended.success()) { it.extendedBolus?.let { eb -> abs(eb.amount - insulin) < EXTENDED_AMOUNT_TOLERANCE } == true }.extendedBolus
        danaPump.fromExtendedBolus(eb)
        rxBus.send(EventPumpStatusChanged(EventPumpStatusChanged.Status.DISCONNECTING))
        return msgExtended.success()
    }

    suspend fun extendedBolusStop(): Boolean {
        if (!isConnected) return false
        rxBus.send(EventPumpStatusChanged(rh.gs(R.string.stoppingextendedbolus)))
        val msgStop = danaRSPacketBolusSetExtendedBolusCancel()
        sendMessage(msgStop)
        val eb = loadEventsUntil(msgStop.success()) { it.extendedBolus == null }.extendedBolus
        danaPump.fromExtendedBolus(eb)
        rxBus.send(EventPumpStatusChanged(EventPumpStatusChanged.Status.DISCONNECTING))
        return msgStop.success()
    }

    /** Profile writing, shared with iOS. Built on first use, when all fields are injected. */
    private val profileCommands by lazy {
        DanaRsProfileCommands(
            aapsLogger = aapsLogger,
            rxBus = rxBus,
            rh = rh,
            danaPump = danaPump,
            link = link,
            statusReader = statusReader,
            packets = DanaRsProfileCommands.Packets(
                basalSetProfileBasalRate = { danaRSPacketBasalSetProfileBasalRate() },
                basalSetProfileNumber = { danaRSPacketBasalSetProfileNumber() },
                bolusSet24CIRCFArray = { danaRSPacketBolusSet24CIRCFArray() }
            )
        )
    }

    override suspend fun updateBasalsInPump(profile: Profile): Boolean = profileCommands.updateBasalsInPump(profile)

    inner class LocalBinder : Binder() {

        val serviceInstance: DanaRSService
            get() = this@DanaRSService
    }

    override fun onBind(intent: Intent): IBinder {
        return mBinder
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    companion object {

        /** Half the extended bolus step of the Dana pumps. */
        private const val EXTENDED_AMOUNT_TOLERANCE = 0.025
    }
}