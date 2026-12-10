package app.aaps.core.interfaces.aps

/**
 * The last HRV value that AIMI read from the health store, for places that only show it, like the
 * Garmin watch.
 *
 * AIMI writes it when it builds its physio snapshot (`HealthContextRepository`). Nothing here changes
 * what the loop does. With another APS plugin, with the HRV switch off, or before the first read,
 * nothing is written and [current] returns null.
 */
interface HrvStatus {

    /** Stores the newest value. Called by AIMI. */
    fun update(snapshot: HrvStatusSnapshot)

    /**
     * The newest value, or null when there is none or AIMI did not write it within [maxAgeMs]. A
     * stopped loop or a switched off HRV input must not leave an old value on the watch.
     */
    fun current(nowMs: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): HrvStatusSnapshot?

    companion object {

        /** Two hours. The value itself changes about once a day; this only checks that AIMI still reads it. */
        const val DEFAULT_MAX_AGE_MS: Long = 2L * 60 * 60 * 1000
    }
}

/**
 * One HRV value as AIMI uses it.
 *
 * @param valueMs the HRV in ms: the mean over the last night when there is sleep data, else the newest sample.
 * @param metric `RMSSD` or `SDNN`. A string, because the metric type lives in `plugins:aps`.
 * @param measuredAtMs the time of the newest HRV sample.
 * @param baselineMs the person's own HRV baseline in ms, null when there is none yet.
 * @param updatedAtMs when AIMI wrote this value.
 */
data class HrvStatusSnapshot(
    val valueMs: Double,
    val metric: String,
    val measuredAtMs: Long,
    val baselineMs: Double?,
    val updatedAtMs: Long,
)
