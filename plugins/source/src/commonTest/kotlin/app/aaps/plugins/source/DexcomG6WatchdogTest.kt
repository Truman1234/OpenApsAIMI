package app.aaps.plugins.source

import kotlin.test.Test
import kotlin.test.assertEquals

class DexcomG6WatchdogTest {

    @Test
    fun aDriverOnTimeNeedsNothing() {
        val watchdog = DexcomG6Watchdog()
        assertEquals(DexcomG6Watchdog.Action.NONE, watchdog.check(null))
    }

    @Test
    fun aStuckDriverIsRestartedQuietlyTwiceThenThePersonIsTold() {
        val watchdog = DexcomG6Watchdog()
        assertEquals(DexcomG6Watchdog.Action.RESTART, watchdog.check(1_000L))
        assertEquals(DexcomG6Watchdog.Action.RESTART, watchdog.check(1_000L))
        assertEquals(DexcomG6Watchdog.Action.RESTART_AND_ALERT, watchdog.check(1_000L))
        assertEquals(DexcomG6Watchdog.Action.RESTART_AND_ALERT, watchdog.check(1_000L))
    }

    @Test
    fun aDriverBackOnTimeStartsTheCountAgain() {
        val watchdog = DexcomG6Watchdog()
        watchdog.check(1_000L)
        watchdog.check(1_000L)
        assertEquals(DexcomG6Watchdog.Action.NONE, watchdog.check(null))
        assertEquals(DexcomG6Watchdog.Action.RESTART, watchdog.check(2_000L))
        watchdog.reset()
        assertEquals(DexcomG6Watchdog.Action.RESTART, watchdog.check(3_000L))
    }
}
