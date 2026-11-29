package app.aaps.plugins.libre3

import app.aaps.core.interfaces.pump.ble.session.BleRestoreIdentifier
import app.aaps.core.interfaces.pump.ble.session.CoreBluetoothCentral
import app.aaps.plugins.libre3.gatt.Libre3GattClient
import app.aaps.plugins.libre3.gatt.Libre3GattClientIos
import app.aaps.plugins.libre3.gatt.Libre3IosPeripheralBook
import app.aaps.plugins.libre3.gatt.Libre3IosRadio
import app.aaps.plugins.libre3.identity.Libre3SensorPrefs
import app.aaps.plugins.libre3.identity.Libre3SensorPrefsIos

/**
 * [Libre3Platform] on iPhone: the same two favours as on Android, over CoreBluetooth and
 * `NSUserDefaults`.
 *
 * ## One central, built here, opened here
 *
 * [Libre3IosRadio] needs the central's events before the central is opened, because iOS delivers
 * `willRestoreState` while the manager is still being built. So this class builds the central,
 * wires the radio to it and opens it, in that order.
 *
 * The central uses [BleRestoreIdentifier.LIBRE3]. Every central in the process needs its own
 * identifier, so **build this class once per process** and hand the same object to every driver
 * instance (production and pre-soak). A second instance would open a second central on the same
 * identifier, which `CoreBluetoothCentral.open` refuses to give the key to.
 *
 * ⚠️ Building this object **asks iOS for Bluetooth**: a `CBCentralManager` is what raises the
 * permission prompt. Build it when the plugin starts, never while the dependency graph is being
 * assembled.
 */
class Libre3IosPlatform : Libre3Platform {

    private val central = CoreBluetoothCentral(BleRestoreIdentifier.LIBRE3)

    private val radio = Libre3IosRadio(central)

    private val book = Libre3IosPeripheralBook()

    init {
        central.events = radio::onEvent
        central.open()
    }

    override fun sensorPrefs(fileName: String): Libre3SensorPrefs = Libre3SensorPrefsIos(fileName)

    /**
     * A fresh client for one connection attempt, registered beside any client that still has a
     * link. The client a finished attempt left behind is dropped here, once it has disconnected.
     */
    override fun gattClient(): Libre3GattClient {
        val created = Libre3GattClientIos(central = central, radio = radio, book = book)
        radio.attach(created)
        return created
    }
}
