package app.aaps.workflow

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When a new BG may start the loop, with a minimum time between loop runs.
 *
 * In commonTest, so this runs on iOS too, where the 1 minute Libre 3 makes it matter.
 */
class LoopSpacingTest {

    private val t0 = 1_800_000_000_000L
    private fun min(m: Long) = m * 60_000L

    @Test
    fun zeroMeansEveryBg() {
        assertFalse(isTooSoonForLoop(t0 + min(1), t0, 0))
    }

    @Test
    fun firstBgIsNeverSkipped() {
        assertFalse(isTooSoonForLoop(t0, 0L, 5))
    }

    @Test
    fun oneMinuteSensorRunsOnEveryFifthBg() {
        assertTrue(isTooSoonForLoop(t0 + min(1), t0, 5))
        assertTrue(isTooSoonForLoop(t0 + min(4), t0, 5))
        assertFalse(isTooSoonForLoop(t0 + min(5), t0, 5))
    }

    @Test
    fun fiveMinuteSensorWithEarlyReadingIsNotSkipped() {
        assertFalse(isTooSoonForLoop(t0 + min(5) - 20_000L, t0, 5))
    }

    @Test
    fun readingFarTooEarlyIsSkipped() {
        assertTrue(isTooSoonForLoop(t0 + min(5) - 40_000L, t0, 5))
    }
}
