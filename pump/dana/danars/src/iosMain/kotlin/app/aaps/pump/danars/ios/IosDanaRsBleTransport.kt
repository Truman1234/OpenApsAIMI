package app.aaps.pump.danars.ios

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.pump.ble.BleTransport
import app.aaps.core.interfaces.pump.ble.session.IosBleTransport
import app.aaps.pump.danars.session.DanaRsBleProfile

/**
 * The Bluetooth transport of the Dana RS / Dana-i driver on iOS (CoreBluetooth).
 *
 * The shared [IosBleTransport] already does the general work: connect, find the service, switch on the
 * notifications, write, and tell the listener about every step. Dana only adds its own layout, see
 * [DanaRsBleProfile].
 *
 * Build the session with `requiresBond = false` on top of this transport: iOS has no system bond that the
 * app can ask for.
 *
 * Every Bluetooth failure (radio not on, connect refused, a failed write) goes to the log under PUMPBTCOMM.
 */
fun createIosDanaRsBleTransport(aapsLogger: AAPSLogger): BleTransport =
    IosBleTransport(
        profile = DanaRsBleProfile.profile,
        onFailure = { failure -> aapsLogger.warn(LTag.PUMPBTCOMM, "Bluetooth failure: $failure") }
    )
