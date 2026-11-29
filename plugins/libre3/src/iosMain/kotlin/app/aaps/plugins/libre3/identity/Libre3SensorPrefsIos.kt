package app.aaps.plugins.libre3.identity

import app.aaps.plugins.libre3.slotSensorStore
import platform.Foundation.NSUserDefaults

/**
 * [Libre3SensorPrefs] on iPhone, over `NSUserDefaults`.
 *
 * The file name of the Android side becomes a suite name here, so each sensor slot keeps its own
 * store, as it does on a phone. The data is private to the app on both platforms: a suite lives in
 * the app container, the same way a private `SharedPreferences` file lives in the app's data
 * folder. It is not encrypted on either one, so the PIN and the pairing key are as safe as the app
 * container is, and no safer.
 *
 * `NSUserDefaults` differs from `SharedPreferences` in three ways this class has to hide, because
 * [Libre3SensorPrefs] is one contract that both platforms answer the same way:
 *
 * - **A missing key reads as zero or false, not as missing.** `integerForKey` and `boolForKey`
 *   answer `0` or `false` for "absent" as well as for a stored zero, so every getter asks
 *   `objectForKey` first and only then reads the value.
 * - **There is no batch.** The changes of one edit call are collected and written in one pass at
 *   the end of the block, which is as close as this store gets.
 * - **There is no `commit`.** See [editAndWait] for what "on the disk" means here.
 *
 * Same shape as `OnePlusSensorPrefsIos` in the Dexcom ONE+ module, which runs on the same phone.
 */
internal class Libre3SensorPrefsIos(suiteName: String) : Libre3SensorPrefs {

    /**
     * The slot's own suite.
     *
     * The name comes from `Libre3SensorStore.prefsFileName`, so it is never the bundle id and never
     * the global domain, the two names `initWithSuiteName:` refuses.
     */
    private val defaults: NSUserDefaults = NSUserDefaults(suiteName = suiteName)

    override fun getString(key: String): String? = defaults.stringForKey(key)

    override fun getInt(key: String, defaultValue: Int): Int =
        if (defaults.objectForKey(key) == null) defaultValue else defaults.integerForKey(key).toInt()

    override fun getLong(key: String, defaultValue: Long): Long =
        if (defaults.objectForKey(key) == null) defaultValue else defaults.integerForKey(key)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        if (defaults.objectForKey(key) == null) defaultValue else defaults.boolForKey(key)

    /**
     * Writes the changes and asks the system to store them.
     *
     * A write to `NSUserDefaults` goes from the app to the system's settings process at once, so
     * a crash of the app after this returns does not lose it. That is the case the driver cares
     * about: the PIN and the key of a sensor that was taken over must not be lost by a crash.
     * `synchronize` is called on top and its answer is returned. Apple says it is not needed any
     * more, and it normally answers true, but if it ever says false the driver hears false.
     */
    override fun editAndWait(block: Libre3SensorPrefs.Editor.() -> Unit): Boolean {
        val editor = IosEditor()
        editor.block()
        editor.applyTo(defaults)
        return defaults.synchronize()
    }

    override fun edit(block: Libre3SensorPrefs.Editor.() -> Unit) {
        val editor = IosEditor()
        editor.block()
        editor.applyTo(defaults)
    }

    /** Collects one edit block, then writes it in a single pass. */
    private class IosEditor : Libre3SensorPrefs.Editor {

        /** Changes in the order they were made. A null value means "remove this key". */
        private val changes = mutableListOf<Pair<String, Any?>>()

        private var clearFirst = false

        override fun putString(key: String, value: String?) {
            changes += key to value
        }

        override fun putInt(key: String, value: Int) {
            changes += key to value
        }

        override fun putLong(key: String, value: Long) {
            changes += key to value
        }

        override fun putBoolean(key: String, value: Boolean) {
            changes += key to value
        }

        override fun remove(key: String) {
            changes += key to null
        }

        override fun clear() {
            clearFirst = true
            changes.clear()
        }

        fun applyTo(defaults: NSUserDefaults) {
            if (clearFirst) {
                // Only this suite's own keys, the same reach `SharedPreferences.clear()` has.
                defaults.dictionaryRepresentation().keys.forEach { key ->
                    (key as? String)?.let { defaults.removeObjectForKey(it) }
                }
            }
            changes.forEach { (key, value) ->
                when (value) {
                    null       -> defaults.removeObjectForKey(key)
                    is String  -> defaults.setObject(value, forKey = key)
                    is Long    -> defaults.setInteger(value, forKey = key)
                    is Int     -> defaults.setInteger(value.toLong(), forKey = key)
                    is Boolean -> defaults.setBool(value, forKey = key)
                    else       -> defaults.setObject(value.toString(), forKey = key)
                }
            }
        }
    }
}

/**
 * The store of one sensor slot on iPhone, without a Bluetooth central.
 *
 * `Libre3IosPlatform` would give the same store, but building it opens the central and asks iOS for
 * Bluetooth. Reading what was stored about a sensor must not do that, so the store is built from
 * the key-value files alone. Both paths read and write the same suites.
 *
 * @param namespace null for the slot that feeds the loop, `Libre3CgmDrivers.STAGING_NAMESPACE` for
 *   the pre-soak.
 */
fun Libre3SensorStore(namespace: String? = null): Libre3SensorStore =
    slotSensorStore(namespace) { fileName -> Libre3SensorPrefsIos(fileName) }
