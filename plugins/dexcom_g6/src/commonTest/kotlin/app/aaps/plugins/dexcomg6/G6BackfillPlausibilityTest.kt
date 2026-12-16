package app.aaps.plugins.dexcomg6

import app.aaps.plugins.dexcomg6.parse.G6Crc16
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Single backfill readings that cannot be real are dropped (G6SensorKit PR 16): later than the
 * transmitter clock, or from before the running sensor session.
 */
class G6BackfillPlausibilityTest {

    private fun point(time: Long) = G6GlucosePoint(time, false, 120, G6CalibrationState(6), 0)

    @Test
    fun readingsInsideTheSessionAndUpToTheClockAreKept() {
        val now = 1_000_000L
        val points = listOf(point(900_000L), point(now), point(now + G6SessionTiming.BACKFILL_FUTURE_MARGIN_SECONDS))
        assertEquals(points, plausibleBackfill(points, now, 800_000L))
    }

    @Test
    fun aReadingAfterTheClockAndItsMarginIsDropped() {
        val now = 1_000_000L
        val kept = plausibleBackfill(listOf(point(990_000L), point(now + G6SessionTiming.BACKFILL_FUTURE_MARGIN_SECONDS + 1L)), now, null)
        assertEquals(listOf(990_000L), kept.map { it.timestampDexSeconds })
    }

    @Test
    fun aReadingBeforeTheSessionStartIsDropped() {
        val kept = plausibleBackfill(listOf(point(799_999L), point(800_000L)), 1_000_000L, 800_000L)
        assertEquals(listOf(800_000L), kept.map { it.timestampDexSeconds })
    }

    @Test
    fun unknownBoundsAreNotChecked() {
        val points = listOf(point(1L), point(Long.MAX_VALUE / 2))
        assertEquals(points, plausibleBackfill(points, null, null))
    }

    @Test
    fun listenOnlyDropsAFutureReadingFromTheOtherAppsBackfill() {
        val session = G6ListenSession(transmitterId = "123456", nowMs = { 1_000_000L }, log = G6CommLog())
        session.accept(G6Characteristic.CONTROL, g6TimeRx())
        val future = G6_FIXTURE_TRANSMITTER_TIME + G6SessionTiming.BACKFILL_FUTURE_MARGIN_SECONDS + 1L
        val frame = g6BackfillFrame(5_730_698L, future)
        session.accept(G6Characteristic.CONTROL, g6BackfillAck(frame.size, G6Crc16.value(frame), 5_730_698L, future))
        val turn = session.accept(G6Characteristic.BACKFILL, frame)
        assertEquals(listOf(5_730_698L), turn.backfillGlucose.map { it.timestampDexSeconds })
        assertEquals(listOf(5_730_698L), session.backfill.map { it.timestampDexSeconds })
        assertTrue(turn.events.any { "backfill dropped 1 readings" in it.text })
    }

    @Test
    fun listenOnlyDropsAReadingFromBeforeTheSession() {
        val session = G6ListenSession(transmitterId = "123456", nowMs = { 1_000_000L }, log = G6CommLog())
        session.accept(G6Characteristic.CONTROL, g6TimeRx())
        val old = G6_FIXTURE_SESSION_START - 300L
        val frame = g6BackfillFrame(old, 5_730_698L)
        session.accept(G6Characteristic.CONTROL, g6BackfillAck(frame.size, G6Crc16.value(frame), old, 5_730_698L))
        val turn = session.accept(G6Characteristic.BACKFILL, frame)
        assertEquals(listOf(5_730_698L), turn.backfillGlucose.map { it.timestampDexSeconds })
    }
}
