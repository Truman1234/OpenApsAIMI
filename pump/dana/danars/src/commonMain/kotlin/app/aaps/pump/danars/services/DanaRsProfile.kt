package app.aaps.pump.danars.services

import app.aaps.core.data.pump.defs.PumpDescription
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.PumpEnactResult
import app.aaps.core.interfaces.pump.PumpProfile
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventPumpStatusChanged
import app.aaps.core.ui.CoreUiStrings
import app.aaps.pump.dana.DanaPump
import app.aaps.pump.dana.DanaStrings
import app.aaps.pump.danars.comm.DanaRSPacket
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetProfileBasalRate
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetProfileNumber
import app.aaps.pump.danars.comm.DanaRSPacketBolusSet24CIRCFArray
import kotlin.math.abs

/** The profile commands that talk to the pump. [DanaRsProfileCommands] is the shared implementation. */
interface DanaRsProfileDriver {

    /** Reads all status of the pump, also the basal rates it runs */
    suspend fun readPumpStatus()

    /** Writes the basal rates of [profile] to the pump. True when the pump took them. */
    suspend fun updateBasalsInPump(profile: Profile): Boolean
}

/**
 * Writes the basal profile to a Dana RS / Dana-i.
 *
 * This is the profile part of the Android `DanaRSService`, moved here so Android and iOS run the same
 * steps. AAPS always writes basal profile 0 and makes it the active one. After the write the whole status
 * is read again, so `isThisProfileSet` compares with the rates the pump really has.
 */
class DanaRsProfileCommands(
    private val aapsLogger: AAPSLogger,
    private val rxBus: RxBus,
    private val rh: TextResolver,
    private val danaPump: DanaPump,
    private val link: DanaRsLink,
    private val statusReader: DanaRsStatusReader,
    private val packets: Packets
) {

    /** The packets this class sends. Each call gives a new packet. */
    class Packets(
        val basalSetProfileBasalRate: () -> DanaRSPacketBasalSetProfileBasalRate,
        val basalSetProfileNumber: () -> DanaRSPacketBasalSetProfileNumber,
        val bolusSet24CIRCFArray: () -> DanaRSPacketBolusSet24CIRCFArray
    )

    /** The pump answered and did not report an error. A packet without an answer is not accepted. */
    private fun DanaRSPacket.accepted(): Boolean = isReceived && success()

    suspend fun updateBasalsInPump(profile: Profile): Boolean {
        if (!link.isConnected) return false
        rxBus.send(EventPumpStatusChanged(rh.gs(DanaStrings.updatingbasalrates)))
        val basal = danaPump.buildDanaRProfileRecord(profile)
        val msgSet = packets.basalSetProfileBasalRate().with(0, basal)
        link.sendMessage(msgSet)
        // As DanaKit (iAPS, Trio) does it: a profile the pump did not take is not made active. Before, the old
        // rates of profile 0 were made active, and the result came only from the first packet.
        var accepted = msgSet.accepted()
        if (accepted) {
            val msgActivate = packets.basalSetProfileNumber().with(0)
            link.sendMessage(msgActivate)
            accepted = msgActivate.accepted()
            if (!accepted) aapsLogger.error(LTag.PUMPCOMM, "The pump did not make basal profile 0 active")
        } else aapsLogger.error(LTag.PUMPCOMM, "The pump did not take the basal rates")
        if (accepted && danaPump.profile24) {
            val msgProfile = packets.bolusSet24CIRCFArray().with(profile)
            link.sendMessage(msgProfile)
        }
        // Always read again: the pump state is then known, also after a failed write
        statusReader.readPumpStatus()
        rxBus.send(EventPumpStatusChanged(EventPumpStatusChanged.Status.DISCONNECTING))
        return accepted
    }
}

/**
 * The profile decisions of the Dana RS / Dana-i pump plugin. Moved here from the Android `DanaRSPlugin`
 * so the iOS pump makes the same decisions.
 *
 * @param driver reads and writes the pump. Null when no connection to the pump exists (on Android: no bound service).
 */
class DanaRsProfileLogic(
    private val aapsLogger: AAPSLogger,
    private val rh: TextResolver,
    private val danaPump: DanaPump,
    private val pumpEnactResultProvider: () -> PumpEnactResult,
    private val pumpDescription: () -> PumpDescription,
    private val isInitialized: () -> Boolean,
    private val driver: () -> DanaRsProfileDriver?
) {

    suspend fun setNewBasalProfile(profile: PumpProfile): PumpEnactResult {
        val result = pumpEnactResultProvider()
        // Not read since the app start: read the pump first, the queue has connected for this write. Refused without a
        // read, the write saved no EffectiveProfileSwitch, KeepAlive then asked only for the profile again and never for
        // a status read, and the pump was never read.
        if (!isInitialized()) driver()?.readPumpStatus()
        if (!isInitialized()) {
            aapsLogger.error("setNewBasalProfile not initialized")
            // Still not initialized after the read: nothing was written. success=false, so no EffectiveProfileSwitch is
            // saved for a profile the pump does not run (#5487). cancelled=true keeps it quiet: it is not a failed write,
            // and KeepAlive sends the profile again while the requested switch is not running. Profile-set notifications
            // (OK / clear-failed) are owned centrally by CommandQueueImplementation.onProfileChanged.
            result.success = false
            result.cancelled = true
            result.comment = rh.gs(CoreUiStrings.pump_not_initialized_profile_not_set)
            return result
        }
        return if (driver()?.updateBasalsInPump(profile) != true) {
            // FAILED_UPDATE_PROFILE posted centrally (onProfileChanged) from success=false; comment carries the reason.
            result.comment = rh.gs(CoreUiStrings.failed_update_basal_profile)
            result
        } else {
            result.success = true
            result.enacted = true
            result.comment = "OK"
            result
        }
    }

    fun isThisProfileSet(profile: PumpProfile): Boolean {
        if (!isInitialized()) return true
        val pumpProfiles = danaPump.pumpProfiles ?: return true
        val basalValues = if (danaPump.basal48Enable) 48 else 24
        val basalIncrement = if (danaPump.basal48Enable) 30 * 60 else 60 * 60
        for (h in 0 until basalValues) {
            val pumpValue = pumpProfiles[danaPump.activeProfile][h]
            val profileValue = profile.getBasalTimeFromMidnight(h * basalIncrement)
            if (abs(pumpValue - profileValue) > pumpDescription().basalStep) {
                aapsLogger.debug(LTag.PUMP, "Diff found. Hour: $h Pump: $pumpValue Profile: $profileValue")
                return false
            }
        }
        return true
    }
}
