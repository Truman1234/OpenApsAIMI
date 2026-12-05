package app.aaps.plugins.sync.wear.wearintegration

import app.aaps.core.data.model.TDD
import app.aaps.core.interfaces.rx.weardata.EventData
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatchStatsTest {

    @Test
    fun countsLikeTheTirCalculator() {
        // 39 is the first valid value, 70 and 180 are in the range, 38 is a sensor error
        val stats = WatchStats.glucose(listOf(38.0, 39.0, 69.9, 70.0, 120.0, 180.0, 180.1, 250.0), 70.0, 180.0)!!

        assertEquals(2, stats.below)
        assertEquals(3, stats.inRange)
        assertEquals(2, stats.above)
    }

    @Test
    fun meanAndStandardDeviationIgnoreErrors() {
        val stats = WatchStats.glucose(listOf(20.0, 100.0, 140.0), 70.0, 180.0)!!

        assertEquals(120.0, stats.meanMgdl)
        assertTrue(abs(stats.sdMgdl - 20.0) < 1e-9)
    }

    @Test
    fun noValidReadingGivesNothing() {
        assertNull(WatchStats.glucose(emptyList(), 70.0, 180.0))
        assertNull(WatchStats.glucose(listOf(10.0), 70.0, 180.0))
    }

    @Test
    fun aDayWithoutTotalAddsBasalAndBolus() {
        val day = WatchStats.tdd(5L, TDD(timestamp = 5L, basalAmount = 10.0, bolusAmount = 12.5))

        assertEquals(EventData.StatsTdd(date = 5L, basal = 10.0, bolus = 12.5, total = 22.5), day)
    }

    @Test
    fun statsDataSurvivesTheWayToTheWatch() {
        val data = EventData.StatsData(
            timeStamp = 1L, lowMgdl = 70.0, highMgdl = 180.0,
            today = EventData.StatsGlucose(1, 2, 3, 120.0, 30.0),
            tddDays = listOf(EventData.StatsTdd(0L, 10.0, 12.0, 22.0))
        )

        val back = EventData.deserialize(data.serialize())

        assertIs<EventData.StatsData>(back)
        assertEquals(data, back)
    }
}
