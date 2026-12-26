package app.aaps.pump.danars.ios

import app.aaps.core.data.pump.defs.ManufacturerType
import app.aaps.core.data.pump.defs.PumpDescription
import app.aaps.core.data.pump.defs.PumpType
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.DetailedBolusInfo
import app.aaps.core.interfaces.pump.Pump
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.pump.PumpProfile
import app.aaps.core.interfaces.pump.PumpRate
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.defs.fillFor
import app.aaps.core.interfaces.pump.mapState
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.pump.dana.DanaPump
import app.aaps.pump.dana.keys.DanaStringNonKey
import app.aaps.pump.danars.comm.DanaRSPacket
import app.aaps.pump.danars.services.DanaRsBolusLogic
import app.aaps.pump.danars.services.DanaRsLink
import app.aaps.pump.danars.services.DanaRsProfileCommands
import app.aaps.pump.danars.services.DanaRsProfileDriver
import app.aaps.pump.danars.services.DanaRsProfileLogic
import app.aaps.pump.danars.services.DanaRsStatusReader
import app.aaps.pump.danars.services.DanaRsTempBasalLogic
import app.aaps.pump.danars.session.DanaRsSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * The iOS implementation of [Pump] for Dana RS / Dana-i.
 *
 * Identity and the status fields ([reservoirLevel], [batteryLevel], [baseBasalRate], ...) come
 * straight from [DanaPump], the same shared object Android fills from the same packets - so
 * nothing here duplicates that data.
 *
 * [getPumpStatus] runs the same [DanaRsStatusReader] as Android: all status packets, the clock check
 * and correction, and the pump history (`loadEvents`), which goes into the database through PumpSync.
 * Temp basals, boluses and profile writes run the same shared [DanaRsTempBasalLogic], [DanaRsBolusLogic]
 * and [DanaRsProfileLogic] as Android, but only when the person turned on [DanaRsIosBooleanKey.AllowTempBasal],
 * [DanaRsIosBooleanKey.AllowBolus] or [DanaRsIosBooleanKey.AllowProfile]; otherwise they fail closed. Every other method that would move insulin fails closed with [failClosed]
 * until the maintainer enables it after a real pump test.
 */
class IosDanaRsPump(
    private val aapsLogger: AAPSLogger,
    private val rh: TextResolver,
    private val danaPump: DanaPump,
    /**
     * Built lazily, on the first real connect attempt. Constructing a [DanaRsSession] builds the
     * [app.aaps.core.interfaces.pump.ble.session.IosBleTransport] under it, and that transport
     * opens CoreBluetooth in its own constructor - which is what makes iOS ask for the Bluetooth
     * permission. Nothing here must do that just by existing, since `isConfigured()` is false for
     * everyone until step 4d's pairing wizard exists, so no connect should ever really happen yet.
     */
    private val session: Lazy<DanaRsSession>,
    private val preferences: Preferences,
    private val pumpEnactResultProvider: () -> PumpEnactResult,
    /** Builds the shared reader for a connection and a pump. Called once, on the first status read. */
    statusReader: (link: DanaRsLink, pump: Pump) -> DanaRsStatusReader,
    /** Builds the shared temp basal logic over the same connection and reader. Called once, on the first temp basal. */
    tempBasal: (link: DanaRsLink, reader: DanaRsStatusReader, pump: Pump) -> DanaRsTempBasalLogic,
    /** Builds the shared bolus logic over the same connection. Called once, on the first bolus or stop. */
    bolus: (link: DanaRsLink, pump: Pump) -> DanaRsBolusLogic,
    /** Builds the shared profile writing over the same connection and reader. Called once, on the first profile write. */
    profileCommands: (link: DanaRsLink, reader: DanaRsStatusReader) -> DanaRsProfileCommands,
    private val scope: CoroutineScope
) : Pump {

    /** Sends over the session. Reading it builds the session, so only use it when a connect is wanted. */
    private val link = object : DanaRsLink {
        override val isConnected: Boolean get() = session.isInitialized() && session.value.isConnected
        override suspend fun sendMessage(message: DanaRSPacket) {
            session.value.sendMessage(message)
        }

        override suspend fun disconnect(reason: String) {
            if (session.isInitialized()) session.value.disconnect(reason)
        }
    }

    private val reader: DanaRsStatusReader by lazy { statusReader(link, this) }

    private val tempBasalLogic: DanaRsTempBasalLogic by lazy { tempBasal(link, reader, this) }

    private val bolusLogic: DanaRsBolusLogic by lazy { bolus(link, this) }

    private val profileWriter: DanaRsProfileCommands by lazy { profileCommands(link, reader) }

    /** Reads and writes over the session. Built on first use, so building this pump opens no Bluetooth. */
    private val profileDriver = object : DanaRsProfileDriver {
        override suspend fun readPumpStatus() = reader.readPumpStatus()
        override suspend fun updateBasalsInPump(profile: Profile): Boolean = profileWriter.updateBasalsInPump(profile)
    }

    private val profileLogic = DanaRsProfileLogic(
        aapsLogger = aapsLogger,
        rh = rh,
        danaPump = danaPump,
        pumpEnactResultProvider = pumpEnactResultProvider,
        pumpDescription = { pumpDescription },
        isInitialized = { isInitialized() },
        driver = { profileDriver }
    )

    /** Profile writes only when the person turned them on for this iPhone, see [DanaRsIosBooleanKey.AllowProfile] */
    private fun profileAllowed(): Boolean = preferences.get(DanaRsIosBooleanKey.AllowProfile)

    /** Boluses only when the person turned them on for this iPhone, see [DanaRsIosBooleanKey.AllowBolus] */
    private fun bolusAllowed(): Boolean = preferences.get(DanaRsIosBooleanKey.AllowBolus)

    /** Temp basals only when the person turned them on for this iPhone, see [DanaRsIosBooleanKey.AllowTempBasal] */
    private fun tempBasalAllowed(): Boolean = preferences.get(DanaRsIosBooleanKey.AllowTempBasal)

    override val lastDataTime: StateFlow<Long> = danaPump.lastConnectionFlow
    override val lastBolusTime: StateFlow<Long?> = danaPump.lastBolusTimeFlow
    override val lastBolusAmount: StateFlow<PumpInsulin?> = danaPump.lastBolusAmountFlow.mapState { it?.let(::PumpInsulin) }
    override val reservoirLevel: StateFlow<PumpInsulin> = danaPump.reservoirRemainingUnitsFlow.mapState(::PumpInsulin)
    override val batteryLevel: StateFlow<Int?> = danaPump.batteryRemainingFlow
    override val baseBasalRate get() = PumpRate(danaPump.currentBasal)

    override val pumpDescription: PumpDescription
        get() = danaPump.applyReadSteps(PumpDescription().fillFor(danaPump.pumpType()))

    override fun manufacturer(): ManufacturerType = ManufacturerType.Sooil
    override fun model(): PumpType = danaPump.pumpType()
    override fun serialNumber(): String = danaPump.serialNumber

    override fun isConfigured(): Boolean =
        preferences.get(DanaStringNonKey.MacAddress).isNotEmpty() && preferences.get(DanaStringNonKey.RsName).isNotEmpty()

    override fun isInitialized(): Boolean =
        isConfigured() && danaPump.lastConnection > 0 && danaPump.maxBasal > 0 && danaPump.isRSPasswordOK

    override fun isSuspended(): Boolean =
        danaPump.pumpSuspended || danaPump.errorState != DanaPump.ErrorState.NONE

    override fun isBusy(): Boolean = false

    // Checked without building the session, so merely showing pump status never opens CoreBluetooth.
    override fun isConnected(): Boolean = session.isInitialized() && session.value.isConnected
    override fun isConnecting(): Boolean = session.isInitialized() && session.value.isConnecting
    override fun isHandshakeInProgress(): Boolean = false

    override fun connect(reason: String) {
        val address = preferences.get(DanaStringNonKey.MacAddress)
        if (address.isEmpty()) return
        aapsLogger.debug(LTag.PUMP, "RS iOS connect from: $reason")
        scope.launch { session.value.connect(reason, address) }
    }

    override fun disconnect(reason: String) {
        if (!session.isInitialized()) return
        aapsLogger.debug(LTag.PUMP, "RS iOS disconnect from: $reason")
        scope.launch { session.value.disconnect(reason) }
    }

    override fun stopConnecting() {
        if (!session.isInitialized()) return
        scope.launch { session.value.stopConnecting() }
    }

    override suspend fun getPumpStatus(reason: String) {
        if (!isConfigured()) return
        // The reader catches and logs its own errors, like the Android service
        reader.readPumpStatus()
    }

    // For the Dana commands of the queue (see `IosDanaRsPlugin`). Blocking like on Android: the Dana
    // interface is not suspend, and the queue calls it on its own worker.

    /** Reads the pump history, so a bolus or temp basal gets into the database */
    fun loadEvents(): PumpEnactResult = runBlocking { reader.loadEvents() }

    fun setUserOptions(): PumpEnactResult = runBlocking { reader.setUserSettings() }

    /** Fails on iOS for now: there is no history browser yet */
    fun loadHistory(type: Byte): PumpEnactResult = runBlocking { reader.loadHistory(type) }

    override fun isThisProfileSet(profile: PumpProfile): Boolean = profileLogic.isThisProfileSet(profile)

    override fun deliveredBasal(): List<Profile.ProfileValue>? =
        if (!isInitialized()) null
        else danaPump.pumpProfiles?.get(danaPump.activeProfile)?.take(24)?.mapIndexed { hour, rate ->
            Profile.ProfileValue(hour * 3600, rate)
        }

    override val isFakingTempsByExtendedBoluses: Boolean = false
    override fun canHandleDST(): Boolean = danaPump.usingUTC

    // -- Dosing: off until the maintainer enables it on iOS after a real pump test -------------

    override suspend fun setNewBasalProfile(profile: PumpProfile): PumpEnactResult =
        if (profileAllowed()) profileLogic.setNewBasalProfile(profile)
        else failClosed(PROFILE_OFF)

    override suspend fun deliverTreatment(detailedBolusInfo: DetailedBolusInfo): PumpEnactResult =
        if (bolusAllowed()) bolusLogic.deliverTreatment(detailedBolusInfo)
        else failClosed(BOLUS_OFF)

    /**
     * Always allowed, also with the switch off: stopping gives no insulin. Not suspend, so the stop runs in
     * [scope] while the bolus itself still waits for its end.
     */
    override fun stopBolusDelivering() {
        if (!session.isInitialized()) return
        scope.launch { bolusLogic.stopBolusDelivering() }
    }

    override suspend fun setTempBasalAbsolute(absoluteRate: Double, durationInMinutes: Int, enforceNew: Boolean, tbrType: PumpSync.TemporaryBasalType): PumpEnactResult =
        if (tempBasalAllowed()) tempBasalLogic.setTempBasalAbsolute(absoluteRate, durationInMinutes, enforceNew, tbrType)
        else failClosed(TEMP_BASAL_OFF)

    override suspend fun setTempBasalPercent(percent: Int, durationInMinutes: Int, enforceNew: Boolean, tbrType: PumpSync.TemporaryBasalType): PumpEnactResult =
        if (tempBasalAllowed()) tempBasalLogic.setTempBasalPercent(percent, durationInMinutes, enforceNew, tbrType)
        else failClosed(TEMP_BASAL_OFF)

    override suspend fun cancelTempBasal(enforceNew: Boolean): PumpEnactResult =
        if (tempBasalAllowed()) tempBasalLogic.cancelTempBasal()
        else failClosed(TEMP_BASAL_OFF)

    override suspend fun setExtendedBolus(insulin: Double, durationInMinutes: Int): PumpEnactResult = failClosed("Dosing not enabled on iOS yet")
    override suspend fun cancelExtendedBolus(): PumpEnactResult = failClosed("Dosing not enabled on iOS yet")

    /** No history reading wired on iOS yet (it needs its own history store, see [app.aaps.pump.dana.database.DanaHistoryRecordStore]). */
    override suspend fun loadTDDs(): PumpEnactResult = failClosed("History not available on iOS yet")

    private fun failClosed(comment: String): PumpEnactResult = pumpEnactResultProvider().success(false).enacted(false).comment(comment)

    private companion object {

        const val TEMP_BASAL_OFF = "Temp basal is off on this iPhone (Dana settings)"
        const val BOLUS_OFF = "Bolus is off on this iPhone (Dana settings)"
        const val PROFILE_OFF = "Basal profile writing is off on this iPhone (Dana settings)"
    }
}
