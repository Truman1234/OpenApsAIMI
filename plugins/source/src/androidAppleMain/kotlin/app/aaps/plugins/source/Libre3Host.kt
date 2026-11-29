package app.aaps.plugins.source

import app.aaps.core.interfaces.source.SensorSlot
import app.aaps.core.keys.interfaces.PreferenceItem
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.plugins.libre3.Libre3CgmDriver
import app.aaps.plugins.libre3.Libre3WarmupState
import app.aaps.plugins.libre3.identity.Libre3SensorStore

/**
 * Everything [Libre3NativePlugin] needs from the phone it runs on.
 *
 * The plugin itself is shared code: the two sensor slots, the pre-soak, the promotion and the
 * ingest path read the same on both platforms. What is not shared is the host around it: the files
 * and the GATT stack the driver works with, the background service, the status-bar message and
 * the setup screens. An iPhone does these things in its own way.
 *
 * This is the Libre 3 partner of [DexcomOnePlusHost]. Each favour is named on its own, so the
 * plugin never has to know what an Android `Context` is.
 *
 * ⚠️ Nothing here may answer with something that pretends to work. A CGM plugin that is switched
 * on and quietly never produces a reading is read by the dosing engine as "no glucose", which is
 * not the same thing as a reading.
 */
interface Libre3Host {

    /**
     * What this phone does differently, or null when there is nothing to say.
     *
     * Shown as the plugin description instead of the generic one. It never locks the switch: it is
     * for limits the person should know about before they rely on the plugin. Null on Android.
     */
    val platformNote: TextRef? get() = null

    /**
     * Give [driver] what it needs from this phone, before anything else is asked of it.
     *
     * This is `Libre3CgmDriver.attach` with the platform filled in by the host. Asked again on every
     * start and before every connect, because the driver registry builds a new instance after the
     * old one was shut down.
     */
    fun attachPlatform(driver: Libre3CgmDriver)

    /**
     * The private key-value store of one sensor slot: its identity, its keys and the marks that let
     * a restart pick the sensor up again.
     *
     * @param namespace null for the slot that feeds the loop, `Libre3CgmDrivers.STAGING_NAMESPACE`
     *   for the pre-soak.
     */
    fun slotStore(namespace: String?): Libre3SensorStore

    /**
     * Ask for, or give back, the privilege that keeps a Bluetooth session alive in the background.
     *
     * On Android that is the `connectedDevice` foreground service. It never throws.
     *
     * @return why the privilege could not be taken, or null when it was taken or given back. The
     *   plugin writes the reason to the log and goes on: a session without the privilege is worse
     *   off, but it must still run.
     */
    fun setSessionServiceWanted(wanted: Boolean): Throwable?

    /** Show the live warm-up / reconnect state of the sensor in [slot] where the user can see it. */
    fun showWarmup(slot: SensorSlot, state: Libre3WarmupState)

    /** Take the warm-up display of [slot] down. */
    fun cancelWarmup(slot: SensorSlot)

    /** Tell the user about a problem that happened while they were not looking. */
    fun alert(message: String)

    /**
     * A reading from the production sensor was stored, at [timestampMs].
     *
     * For a phone that suspends the app: the missed BG readings alarm
     * (`LocalAlertUtils.checkStaleBGAlert`) runs inside the app, so a suspended app that is no
     * longer woken by the sensor would never ring it. iPhone arms a system notification here.
     *
     * Nothing to do by default: on Android the app keeps running, and the periodic maintenance
     * rings the missed-reading alarm as before.
     */
    fun onReadingStored(timestampMs: Long) = Unit

    /** Take down what [onReadingStored] armed, because the plugin stops. Nothing by default. */
    fun cancelMissedReadingAlarm() = Unit

    /**
     * The entries of the settings screen that open this plugin's own screens: status, start and
     * warm-up.
     *
     * @param plugin the plugin these screens act on. It is passed in rather than injected because
     *   the plugin gets the host injected, so a host that asked for the plugin would be a loop.
     */
    fun screenItems(plugin: Libre3NativePlugin): List<PreferenceItem>
}
