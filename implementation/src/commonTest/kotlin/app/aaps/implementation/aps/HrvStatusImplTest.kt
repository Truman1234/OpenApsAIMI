package app.aaps.implementation.aps

import app.aaps.core.interfaces.aps.HrvStatus
import app.aaps.core.interfaces.aps.HrvStatusSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HrvStatusImplTest {

    private val snapshot = HrvStatusSnapshot(
        valueMs = 20.0, metric = "RMSSD", measuredAtMs = 1_000L, baselineMs = 28.0, updatedAtMs = 10_000L
    )

    @Test
    fun emptyBeforeTheFirstUpdate() {
        assertNull(HrvStatusImpl().current(10_000L))
    }

    @Test
    fun givesTheNewestValueWhileAimiStillWritesIt() {
        val status = HrvStatusImpl()
        status.update(snapshot)
        assertEquals(snapshot, status.current(10_000L + HrvStatus.DEFAULT_MAX_AGE_MS))
    }

    @Test
    fun anOldValueCountsAsUnknown() {
        val status = HrvStatusImpl()
        status.update(snapshot)
        assertNull(status.current(10_000L + HrvStatus.DEFAULT_MAX_AGE_MS + 1))
    }
}
