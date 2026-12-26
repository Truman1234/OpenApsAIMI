package app.aaps.pump.danars.ios

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.pump.BolusProgressData
import app.aaps.core.interfaces.pump.DetailedBolusInfoStorage
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.TemporaryBasalStorage
import app.aaps.core.interfaces.queue.CommandQueue
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.dana.DanaPump
import app.aaps.pump.danars.comm.DanaRSMessageHashTable
import app.aaps.pump.danars.comm.DanaRSPacketAPSBasalSetTemporaryBasal
import app.aaps.pump.danars.comm.DanaRSPacketAPSHistoryEvents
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
import app.aaps.pump.danars.comm.DanaRSPacketBolusSetStepBolusStart
import app.aaps.pump.danars.comm.DanaRSPacketBolusSetStepBolusStop
import app.aaps.pump.danars.comm.DanaRSPacketEtcKeepConnection
import app.aaps.pump.danars.comm.DanaRSPacketGeneralGetPumpCheck
import app.aaps.pump.danars.comm.DanaRSPacketGeneralGetShippingInformation
import app.aaps.pump.danars.comm.DanaRSPacketGeneralInitialScreenInformation
import app.aaps.pump.danars.comm.DanaRSPacketOptionGetPumpTime
import app.aaps.pump.danars.comm.DanaRSPacketOptionGetPumpUTCAndTimeZone
import app.aaps.pump.danars.comm.DanaRSPacketOptionGetUserOption
import app.aaps.pump.danars.comm.DanaRSPacketOptionSetPumpTime
import app.aaps.pump.danars.comm.DanaRSPacketOptionSetPumpUTCAndTimeZone
import app.aaps.pump.danars.comm.DanaRSPacketOptionSetUserOption
import app.aaps.pump.danars.encryption.BleEncryption
import app.aaps.pump.danars.services.DanaRsBolusCommands
import app.aaps.pump.danars.services.DanaRsBolusLogic
import app.aaps.pump.danars.services.DanaRsProfileCommands
import app.aaps.pump.danars.services.DanaRsStatusReader
import app.aaps.pump.danars.services.DanaRsTempBasalCommands
import app.aaps.pump.danars.services.DanaRsTempBasalLogic
import app.aaps.pump.danars.session.DanaRsSession
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Builds the iOS Dana RS / Dana-i driver and owns the parts it needs: the transport, the session
 * and the coroutine scope. Same role as `IosMedtrumDriverHost`.
 *
 * Nothing here is wired into the iOS shell yet, and there is no pairing screen (that is step 4d),
 * so [IosDanaRsPlugin] can be built but has no device address to connect to until then.
 */
@SingleIn(AppScope::class)
@Inject
class IosDanaRsDriverHost(
    aapsLogger: AAPSLogger,
    rxBus: RxBus,
    danaPump: DanaPump,
    bleEncryption: BleEncryption,
    dateUtil: DateUtil,
    preferences: Preferences,
    host: IosDanaRsHost,
    danaRSMessageHashTable: DanaRSMessageHashTable,
    pumpEnactResultProvider: () -> PumpEnactResult,
    danaRSPacketEtcKeepConnection: () -> DanaRSPacketEtcKeepConnection,
    danaRSPacketGeneralGetShippingInformation: () -> DanaRSPacketGeneralGetShippingInformation,
    danaRSPacketGeneralGetPumpCheck: () -> DanaRSPacketGeneralGetPumpCheck,
    danaRSPacketBasalGetBasalRate: () -> DanaRSPacketBasalGetBasalRate,
    danaRSPacketGeneralInitialScreenInformation: () -> DanaRSPacketGeneralInitialScreenInformation,
    // For the shared status reader. Providers, so building this host builds none of them: the command
    // queue, PumpSync and the UI need the active pump, and this host is part of the pump plugin.
    rh: TextResolver,
    notificationManager: NotificationManager,
    pumpSync: () -> PumpSync,
    commandQueue: () -> CommandQueue,
    uiInteraction: () -> UiInteraction,
    danaRSPacketBasalGetProfileNumber: () -> DanaRSPacketBasalGetProfileNumber,
    danaRSPacketBolusGetBolusOption: () -> DanaRSPacketBolusGetBolusOption,
    danaRSPacketBolusGetCalculationInformation: () -> DanaRSPacketBolusGetCalculationInformation,
    danaRSPacketBolusGet24CIRCFArray: () -> DanaRSPacketBolusGet24CIRCFArray,
    danaRSPacketBolusGetCIRCFArray: () -> DanaRSPacketBolusGetCIRCFArray,
    danaRSPacketOptionGetUserOption: () -> DanaRSPacketOptionGetUserOption,
    danaRSPacketBolusGetStepBolusInformation: () -> DanaRSPacketBolusGetStepBolusInformation,
    danaRSPacketOptionGetPumpTime: () -> DanaRSPacketOptionGetPumpTime,
    danaRSPacketOptionGetPumpUTCAndTimeZone: () -> DanaRSPacketOptionGetPumpUTCAndTimeZone,
    danaRSPacketOptionSetPumpTime: () -> DanaRSPacketOptionSetPumpTime,
    danaRSPacketOptionSetPumpUTCAndTimeZone: () -> DanaRSPacketOptionSetPumpUTCAndTimeZone,
    danaRSPacketOptionSetUserOption: () -> DanaRSPacketOptionSetUserOption,
    danaRSPacketAPSHistoryEvents: () -> DanaRSPacketAPSHistoryEvents,
    // For the shared temp basal commands
    temporaryBasalStorage: TemporaryBasalStorage,
    danaRSPacketBasalSetTemporaryBasal: () -> DanaRSPacketBasalSetTemporaryBasal,
    danaRSPacketAPSBasalSetTemporaryBasal: () -> DanaRSPacketAPSBasalSetTemporaryBasal,
    danaRSPacketBasalSetCancelTemporaryBasal: () -> DanaRSPacketBasalSetCancelTemporaryBasal,
    // For the shared bolus commands
    bolusProgressData: BolusProgressData,
    detailedBolusInfoStorage: DetailedBolusInfoStorage,
    danaRSPacketBolusSetStepBolusStart: () -> DanaRSPacketBolusSetStepBolusStart,
    danaRSPacketBolusSetStepBolusStop: () -> DanaRSPacketBolusSetStepBolusStop,
    // For the shared profile writing
    danaRSPacketBasalSetProfileBasalRate: () -> DanaRSPacketBasalSetProfileBasalRate,
    danaRSPacketBasalSetProfileNumber: () -> DanaRSPacketBasalSetProfileNumber,
    danaRSPacketBolusSet24CIRCFArray: () -> DanaRSPacketBolusSet24CIRCFArray
) {

    /** Own scope, cancelled in [shutdown] like `IosMedtrumDriverHost`'s. */
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /**
     * The handshake, pairing and packet exchange, built only on first use. `createIosDanaRsBleTransport()`
     * opens CoreBluetooth as soon as it is constructed (see `IosDanaRsBleTransport`'s doc), and that
     * must not happen just because this host exists - see the doc on [IosDanaRsPump]'s `session`.
     * `requiresBond = false`: iOS has no system bond to ask for, unlike Android.
     */
    val session: Lazy<DanaRsSession> = lazy {
        DanaRsSession(
            aapsLogger = aapsLogger,
            rxBus = rxBus,
            danaPump = danaPump,
            bleEncryption = bleEncryption,
            dateUtil = dateUtil,
            preferences = preferences,
            bleTransport = createIosDanaRsBleTransport(aapsLogger),
            host = host,
            findMessage = danaRSMessageHashTable::findMessage,
            scope = scope,
            requiresBond = false
        )
    }

    val driver = IosDanaRsPump(
        aapsLogger = aapsLogger,
        rh = rh,
        danaPump = danaPump,
        session = session,
        preferences = preferences,
        pumpEnactResultProvider = pumpEnactResultProvider,
        statusReader = { link, pump ->
            DanaRsStatusReader(
                aapsLogger = aapsLogger,
                rxBus = rxBus,
                rh = rh,
                dateUtil = dateUtil,
                danaPump = danaPump,
                pumpSync = pumpSync(),
                commandQueue = commandQueue(),
                uiInteraction = uiInteraction(),
                notificationManager = notificationManager,
                pumpEnactResultProvider = pumpEnactResultProvider,
                link = link,
                pump = pump,
                packets = DanaRsStatusReader.Packets(
                    etcKeepConnection = danaRSPacketEtcKeepConnection,
                    generalGetShippingInformation = danaRSPacketGeneralGetShippingInformation,
                    generalGetPumpCheck = danaRSPacketGeneralGetPumpCheck,
                    basalGetProfileNumber = danaRSPacketBasalGetProfileNumber,
                    bolusGetBolusOption = danaRSPacketBolusGetBolusOption,
                    basalGetBasalRate = danaRSPacketBasalGetBasalRate,
                    bolusGetCalculationInformation = danaRSPacketBolusGetCalculationInformation,
                    bolusGet24CIRCFArray = danaRSPacketBolusGet24CIRCFArray,
                    bolusGetCIRCFArray = danaRSPacketBolusGetCIRCFArray,
                    optionGetUserOption = danaRSPacketOptionGetUserOption,
                    generalInitialScreenInformation = danaRSPacketGeneralInitialScreenInformation,
                    bolusGetStepBolusInformation = danaRSPacketBolusGetStepBolusInformation,
                    optionGetPumpTime = danaRSPacketOptionGetPumpTime,
                    optionGetPumpUTCAndTimeZone = danaRSPacketOptionGetPumpUTCAndTimeZone,
                    optionSetPumpTime = danaRSPacketOptionSetPumpTime,
                    optionSetPumpUTCAndTimeZone = danaRSPacketOptionSetPumpUTCAndTimeZone,
                    optionSetUserOption = danaRSPacketOptionSetUserOption,
                    apsHistoryEvents = danaRSPacketAPSHistoryEvents
                ),
                // No history browser on iOS yet, and no iOS store for its records
                historyPackets = null
            )
        },
        tempBasal = { link, reader, pump ->
            val commands = DanaRsTempBasalCommands(
                aapsLogger = aapsLogger,
                rxBus = rxBus,
                rh = rh,
                danaPump = danaPump,
                pumpSync = pumpSync(),
                link = link,
                statusReader = reader,
                packets = DanaRsTempBasalCommands.Packets(
                    generalInitialScreenInformation = danaRSPacketGeneralInitialScreenInformation,
                    basalSetTemporaryBasal = danaRSPacketBasalSetTemporaryBasal,
                    apsBasalSetTemporaryBasal = danaRSPacketAPSBasalSetTemporaryBasal,
                    basalSetCancelTemporaryBasal = danaRSPacketBasalSetCancelTemporaryBasal
                )
            )
            DanaRsTempBasalLogic(
                aapsLogger = aapsLogger,
                rh = rh,
                dateUtil = dateUtil,
                danaPump = danaPump,
                temporaryBasalStorage = temporaryBasalStorage,
                pumpEnactResultProvider = pumpEnactResultProvider,
                pumpDescription = { pump.pumpDescription },
                baseBasalRate = { pump.baseBasalRate.cU },
                driver = { commands }
            )
        },
        bolus = { link, pump ->
            val commands = DanaRsBolusCommands(
                aapsLogger = aapsLogger,
                rxBus = rxBus,
                rh = rh,
                dateUtil = dateUtil,
                preferences = preferences,
                danaPump = danaPump,
                bolusProgressData = bolusProgressData,
                detailedBolusInfoStorage = detailedBolusInfoStorage,
                commandQueue = commandQueue,
                link = link,
                scope = scope,
                packets = DanaRsBolusCommands.Packets(
                    bolusSetStepBolusStart = danaRSPacketBolusSetStepBolusStart,
                    bolusSetStepBolusStop = danaRSPacketBolusSetStepBolusStop,
                    bolusGetStepBolusInformation = danaRSPacketBolusGetStepBolusInformation
                )
            )
            DanaRsBolusLogic(
                aapsLogger = aapsLogger,
                rh = rh,
                dateUtil = dateUtil,
                preferences = preferences,
                danaPump = danaPump,
                detailedBolusInfoStorage = detailedBolusInfoStorage,
                bolusProgressData = bolusProgressData,
                pumpEnactResultProvider = pumpEnactResultProvider,
                pumpDescription = { pump.pumpDescription },
                driver = { commands }
            )
        },
        profileCommands = { link, reader ->
            DanaRsProfileCommands(
                aapsLogger = aapsLogger,
                rxBus = rxBus,
                rh = rh,
                danaPump = danaPump,
                link = link,
                statusReader = reader,
                packets = DanaRsProfileCommands.Packets(
                    basalSetProfileBasalRate = danaRSPacketBasalSetProfileBasalRate,
                    basalSetProfileNumber = danaRSPacketBasalSetProfileNumber,
                    bolusSet24CIRCFArray = danaRSPacketBolusSet24CIRCFArray
                )
            )
        },
        scope = scope
    )

    /**
     * Ends the session and the driver's own work. After this the host must not be used again.
     *
     * [IosDanaRsPump.disconnect] itself does nothing when [session] was never built, so this is
     * safe to call even when the radio was never opened.
     */
    fun shutdown() {
        driver.disconnect("plugin stopped")
        scope.cancel()
    }
}
