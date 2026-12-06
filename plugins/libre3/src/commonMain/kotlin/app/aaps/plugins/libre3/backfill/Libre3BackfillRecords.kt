package app.aaps.plugins.libre3.backfill

import app.aaps.plugins.libre3.Libre3GlucoseSample
import app.aaps.plugins.libre3.parse.Libre3GlucoseParser
import app.aaps.plugins.libre3.parse.Libre3ParseException
import app.aaps.plugins.libre3.warmup.Libre3WarmupClock

/** One stored value that came back from a backfill request. */
data class Libre3BackfillValue(val lifeCount: Int, val rawMgdl: Int)

/**
 * One page of 5 minute values, as the sensor sends it on `HISTORIC_DATA`.
 *
 * Layout, 14 plain bytes, all words little endian: the life counter of the first value, then six
 * values in mg/dL, each 5 life counters after the one before.
 *
 * Ported from RoundWhiteDiscKit `DataPlane/HistoricalReadingPage.swift` at pin `e66da6c` (MIT).
 */
class Libre3HistoricalPage(val startLifeCount: Int, val rawValues: List<Int>) {

    val values: List<Libre3BackfillValue>
        get() = rawValues.mapIndexed { index, raw -> Libre3BackfillValue(startLifeCount + index * SPACING, raw) }

    val endLifeCount: Int get() = startLifeCount + (rawValues.size - 1) * SPACING

    companion object {

        const val PLAINTEXT_SIZE = 14

        /** Life counters between two values of a page. */
        const val SPACING = 5

        fun parse(plaintext: ByteArray): Libre3HistoricalPage {
            if (plaintext.size != PLAINTEXT_SIZE) {
                throw Libre3ParseException("a history page is 14 bytes, not ${plaintext.size}")
            }
            val words = (0 until PLAINTEXT_SIZE step 2).map { u16(plaintext, it) }
            return Libre3HistoricalPage(startLifeCount = words[0], rawValues = words.drop(1))
        }
    }
}

/**
 * One 1 minute record, as the sensor sends it on `CLINICAL_DATA`.
 *
 * Layout, 14 plain bytes, seven little endian words: life counter, three raw sensor words, one
 * reserved word, the glucose of this minute, and the last 5 minute value. Only the first and the
 * sixth are used. The last one belongs to an older life counter that this record does not carry.
 *
 * Ported from RoundWhiteDiscKit `DataPlane/ClinicalReadingRecord.swift` at pin `e66da6c` (MIT).
 */
class Libre3ClinicalRecord(val lifeCount: Int, val rawMgdl: Int) {

    val value: Libre3BackfillValue get() = Libre3BackfillValue(lifeCount, rawMgdl)

    companion object {

        const val PLAINTEXT_SIZE = 14

        fun parse(plaintext: ByteArray): Libre3ClinicalRecord {
            if (plaintext.size != PLAINTEXT_SIZE) {
                throw Libre3ParseException("a clinical record is 14 bytes, not ${plaintext.size}")
            }
            return Libre3ClinicalRecord(lifeCount = u16(plaintext, 0), rawMgdl = u16(plaintext, 10))
        }
    }
}

/**
 * The value as a sample, or null when it may not be used.
 *
 * The same checks as for the 5 minute value inside a live reading: a known start time, a number the
 * sensor may show, and a sensor life past warm-up and before the end. The value carries no trend,
 * because the sensor sends none for it. It is only ever stored as an older value: the plugin refuses
 * it when it is not older than the newest live reading, so the loop never doses on it as "now".
 *
 * @param newestLiveLifeCount the life counter of the newest live reading of this session. A stored
 *   value must be older.
 */
fun Libre3BackfillValue.toSampleOrNull(
    activatedAtMs: Long,
    wearMinutes: Int?,
    warmupMinutes: Int,
    newestLiveLifeCount: Int,
): Libre3GlucoseSample? {
    if (activatedAtMs <= 0L) return null
    if (lifeCount <= 0 || lifeCount >= newestLiveLifeCount) return null
    val mgdl = Libre3GlucoseParser.displayValue(rawMgdl) ?: return null
    val clock = Libre3WarmupClock(lifeCountMinutes = lifeCount, warmupMinutes = warmupMinutes, wearMinutes = wearMinutes)
    if (clock.isWarmingUp || clock.isExpired) return null
    return Libre3GlucoseSample(
        mgdl = mgdl.toDouble(),
        timestampMs = Libre3WarmupClock.sampleTimeMs(activatedAtMs, lifeCount),
        lifeCount = lifeCount,
        trendArrowRaw = null,
        rateOfChangeMgdlPerMin = null,
    )
}

private fun u16(data: ByteArray, offset: Int): Int =
    (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
