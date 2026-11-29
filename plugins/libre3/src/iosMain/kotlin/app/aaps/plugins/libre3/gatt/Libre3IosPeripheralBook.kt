package app.aaps.plugins.libre3.gatt

import platform.Foundation.NSUserDefaults

/**
 * Remembers which iPhone peripheral identifier belongs to which sensor.
 *
 * The NFC step gives the sensor's Bluetooth address, the MAC. CoreBluetooth never shows a MAC: it
 * gives every peripheral its own identifier, a UUID that is only valid on this phone. The two meet
 * once, during a scan, because a Libre 3 sends its MAC, without the colons, as its device name
 * (LibreLoop `LibreLoopPairingService.scanForSensorNG`). After that the identifier is kept here.
 *
 * Keeping it is what makes a reconnect work in the background. With the identifier, iOS can be
 * asked to connect a peripheral it has seen before, and it keeps that request open and wakes the
 * app when the sensor comes. A scan cannot do that: a scan without a service filter finds nothing
 * while the app is in the background.
 *
 * The key is the device name, so the same key is found from the MAC and from a scan result.
 * Nothing secret is stored: a peripheral identifier is not a key to anything.
 */
internal class Libre3IosPeripheralBook {

    private val defaults: NSUserDefaults = NSUserDefaults(suiteName = SUITE)

    /** The identifier last seen for the sensor called [deviceName], or null. */
    fun peripheralFor(deviceName: String): String? = defaults.stringForKey(KEY_PREFIX + deviceName)

    /** Stores [peripheralId] for the sensor called [deviceName]. */
    fun remember(deviceName: String, peripheralId: String) {
        defaults.setObject(peripheralId, forKey = KEY_PREFIX + deviceName)
    }

    /** Forgets the identifier of [deviceName], so the next connect finds the sensor by a scan. */
    fun forget(deviceName: String) {
        defaults.removeObjectForKey(KEY_PREFIX + deviceName)
    }

    companion object {

        private const val SUITE = "libre3_ios_peripherals"
        private const val KEY_PREFIX = "peripheral_"

        /**
         * The device name a Libre 3 advertises for the Bluetooth address [mac]: the address
         * without colons, in upper case. `E0:7D:EA:01:02:03` is advertised as `E07DEA010203`.
         */
        fun deviceNameOf(mac: String): String = mac.replace(":", "").trim().uppercase()
    }
}
