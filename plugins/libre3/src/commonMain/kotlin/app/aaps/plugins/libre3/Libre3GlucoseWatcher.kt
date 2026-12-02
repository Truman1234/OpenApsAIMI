package app.aaps.plugins.libre3

import app.aaps.plugins.libre3.parse.Libre3PatchStatus

/**
 * Callback surface of [Libre3CgmDriver]. The plugin in `:plugins:source` implements it.
 *
 * ⚠️ ASYNC IMPACT: the real driver calls these methods from its own BLE executor thread.
 * Do not block in [onGlucose]; hand the sample to a coroutine scope instead.
 */
interface Libre3GlucoseWatcher {

    fun onWarmup(state: Libre3WarmupState)
    fun onGlucose(sample: Libre3GlucoseSample)

    /**
     * An older 5 minute value that came inside a live reading. It may fill a gap, but it must never
     * replace a stored reading, move the "newest reading" mark or count as a fresh reading. Empty by
     * default, so a watcher that does not want it (the pre-soak slot) ignores it.
     *
     * ⚠️ ASYNC IMPACT: called from the driver's BLE executor thread, right after [onGlucose].
     */
    fun onHistoricalGlucose(sample: Libre3GlucoseSample) {}
    fun onSession(up: Boolean, reason: String?)
    fun onError(message: String, fatal: Boolean)

    /**
     * One health message of the sensor: its own fault code and state. Only the sensor alarms read it;
     * it never changes a glucose value. Empty by default, so a watcher that does not need it (the
     * pre-soak slot) has nothing to write.
     */
    fun onPatchStatus(status: Libre3PatchStatus) {}
}
