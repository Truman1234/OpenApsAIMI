package app.aaps.plugins.libre3.gatt

import app.aaps.core.interfaces.concurrent.AapsLock
import app.aaps.core.interfaces.concurrent.withLock
import app.aaps.core.interfaces.pump.ble.session.BleCentralEvent
import app.aaps.core.interfaces.pump.ble.session.CoreBluetoothCentral
import app.aaps.plugins.libre3.Libre3Log
import app.aaps.plugins.libre3.Libre3LogMarkers

/**
 * Sends the events of the one Libre 3 central to every GATT client, and owns the one scan.
 *
 * `CoreBluetoothCentral` has a single `events` slot, but the driver can have two clients at the
 * same time: one for the sensor that feeds the loop and one for a pre-soak sensor. Both have to
 * hear the central. A client that *replaced* the other would take the production link's events
 * away, which is the one thing the pre-soak slot must never do. So clients are added here, and a
 * client is only dropped once it has disconnected.
 *
 * CoreBluetooth also gives an app only one scan. Each client says here whether it needs one, and
 * the scan runs while at least one client does. A client that stops looking does not stop a scan
 * the other client still needs.
 *
 * Same shape as `OnePlusIosRadio` in the Dexcom ONE+ module.
 *
 * ## A restored link is never taken over
 *
 * iOS can start the app again for a Bluetooth event and hand back the peripherals it kept. Every
 * one of them is released here, for the same reasons the ONE+ driver gives:
 *
 * - The pairing of a Libre 3 runs per link, and the session keys of that link are gone with the
 *   process. There is no session object to carry on with.
 * - Messages from before the relaunch could still arrive on a restored link and be read as current
 *   glucose.
 * - After a relaunch the central knows no characteristics unless iOS happened to keep them, so a
 *   client could not even write.
 *
 * The driver opens a new session from the stored sensor instead, and finds the peripheral again by
 * its identifier (see [Libre3IosPeripheralBook]).
 *
 * ⚠️ ASYNC IMPACT: [onEvent] runs on the central's serial queue. Clients only record what they heard
 * and wake whoever waits. The client list is copied under [lock] and walked outside it.
 */
internal class Libre3IosRadio(private val central: CoreBluetoothCentral) {

    private val lock = AapsLock()
    private val clients = mutableListOf<Libre3GattClientIos>()
    private val scanDemand = mutableSetOf<Libre3GattClientIos>()

    /**
     * Adds [client] and drops clients that have already finished their link.
     *
     * A client that is connecting or connected is kept, so the production link and the pre-soak
     * link run on the one central at the same time.
     */
    fun attach(client: Libre3GattClientIos) {
        lock.withLock {
            clients.removeAll { it !== client && it.isRetired() }
            if (client !in clients) clients.add(client)
        }
    }

    /** [client] needs the scan. Starts it when it is the first one. */
    fun requestScan(client: Libre3GattClientIos) {
        val start = lock.withLock {
            val wasIdle = scanDemand.isEmpty()
            scanDemand.add(client)
            wasIdle
        }
        if (!start) return
        try {
            // No service filter, the same as LibreLoop. A Libre 3 often carries its service UUID
            // in the scan response only, and a filter on it would then find nothing.
            central.startScan()
            Libre3Log.i("${Libre3LogMarkers.SCAN}: scan started")
        } catch (e: Exception) {
            Libre3Log.w("${Libre3LogMarkers.SCAN}: the scan could not start, ${e.message}")
        }
    }

    /** [client] does not need the scan any more. Stops it when nobody else does. */
    fun releaseScan(client: Libre3GattClientIos) {
        val stop = lock.withLock {
            val removed = scanDemand.remove(client)
            removed && scanDemand.isEmpty()
        }
        if (!stop) return
        central.stopScan()
        Libre3Log.i("${Libre3LogMarkers.SCAN}: scan stopped")
    }

    fun onEvent(event: BleCentralEvent) {
        val targets = lock.withLock { clients.toList() }
        targets.forEach { it.onEvent(event) }
        // After the clients, so a client that recognised one of these ids as its own link has
        // already given it up and woken its waiting thread before the peripheral goes away.
        if (event is BleCentralEvent.Restored) releaseRestored(event.ids)
    }

    /**
     * Hangs up on everything iOS handed back.
     *
     * An empty list is normal and is still logged: it means the relaunch happened, which is the
     * fact a bug report needs.
     */
    private fun releaseRestored(ids: List<String>) {
        Libre3Log.i(
            "${Libre3LogMarkers.SESSION}: iOS started the app again and handed back ${ids.size} " +
                "peripheral(s); the Libre 3 driver takes none of them over",
        )
        ids.forEach { id ->
            Libre3Log.i("${Libre3LogMarkers.SESSION}: releasing restored peripheral ***${id.takeLast(5)}")
            central.release(id)
        }
    }
}
