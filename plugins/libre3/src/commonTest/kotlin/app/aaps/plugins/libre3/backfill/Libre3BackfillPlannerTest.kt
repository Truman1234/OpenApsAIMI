package app.aaps.plugins.libre3.backfill

import app.aaps.plugins.libre3.backfill.Libre3BackfillPlanner.Stage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class Libre3BackfillPlannerTest {

    private val t0 = 1_000_000L
    private val minute = 60_000L

    @Test
    fun nothingIsAskedBeforeTheFirstLiveReading() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 900)
        assertNull(planner.next(t0))
        assertNull(planner.msUntilDue(t0))
        assertEquals(Stage.WAIT_FIRST_READING, planner.stage)
    }

    @Test
    fun nothingIsAskedWhenThereWasNoGap() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 999)
        planner.onLiveReading(1000, t0)
        assertEquals(Stage.DONE, planner.stage)
        assertNull(planner.next(t0 + 30 * minute))
    }

    @Test
    fun aGapIsFilledInTheOrderHistoricalThenClinical() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 900)
        planner.onLiveReading(1000, t0)

        // From the last stored value minus 10.
        assertEquals(Libre3BackfillCommand.historical(890), planner.next(t0))
        planner.onSent(Libre3BackfillCommand.historical(890), ok = true, nowMs = t0)
        assertEquals(Stage.DRAINING, planner.stage)

        // Pages arrive. While they do, no second command may go out.
        planner.onHistoricalPage(t0 + 300)
        planner.onHistoricalPage(t0 + 900)
        assertNull(planner.next(t0 + 2_000))
        assertEquals(400L, planner.msUntilDue(t0 + 2_000))

        // 1.5 s without a page: the clinical request for the last 30 minutes.
        assertEquals(Libre3BackfillCommand.clinical(970), planner.next(t0 + 2_400))
        planner.onSent(Libre3BackfillCommand.clinical(970), ok = true, nowMs = t0 + 2_400)
        assertEquals(Stage.TAIL_WAIT, planner.stage)
    }

    @Test
    fun theClinicalRequestWaitsAtMostFifteenSeconds() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 900)
        planner.onLiveReading(1000, t0)
        planner.onSent(assertNotNull(planner.next(t0)), ok = true, nowMs = t0)
        var now = t0
        while (now < t0 + 14_000) {
            now += 1_000
            planner.onHistoricalPage(now)
            assertNull(planner.next(now))
        }
        assertEquals(Libre3BackfillCommand.clinical(970), planner.next(t0 + 15_000))
    }

    @Test
    fun anUnknownLastValueReachesBackThreeHours() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = -1)
        planner.onLiveReading(1000, t0)
        assertEquals(Libre3BackfillCommand.historical(820), planner.next(t0))
    }

    @Test
    fun aLongGapIsCutAtThreeHours() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 100)
        planner.onLiveReading(1000, t0)
        assertEquals(Libre3BackfillCommand.historical(820), planner.next(t0))
    }

    @Test
    fun aLastValueOfAnotherSensorCountsAsUnknown() {
        // A new sensor starts its life counter again, so the stored one is bigger than the live one.
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 15_000)
        planner.onLiveReading(1000, t0)
        assertEquals(Libre3BackfillCommand.historical(820), planner.next(t0))
    }

    @Test
    fun aNewSensorIsNeverAskedFromZero() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = -1)
        planner.onLiveReading(70, t0)
        assertEquals(Libre3BackfillCommand.historical(1), planner.next(t0))
    }

    @Test
    fun aRecentGapSkipsTheHistoryTheSensorDoesNotHaveYet() {
        // The gap started 5 minutes ago. The 5 minute values for it are stored 17 minutes late.
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 995)
        planner.onLiveReading(1000, t0)
        assertEquals(Stage.CLINICAL_DUE, planner.stage)
        assertEquals(Libre3BackfillCommand.clinical(985), planner.next(t0))
    }

    @Test
    fun aRefusedClinicalRequestIsTriedThreeTimesThenLeftOut() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 995)
        planner.onLiveReading(1000, t0)
        val clinical = Libre3BackfillCommand.clinical(985)

        planner.onSent(assertNotNull(planner.next(t0)), ok = false, nowMs = t0)
        assertNull(planner.next(t0 + 1_999))
        assertEquals(clinical, planner.next(t0 + 2_000))
        planner.onSent(clinical, ok = false, nowMs = t0 + 2_000)
        assertNull(planner.next(t0 + 5_999))
        assertEquals(clinical, planner.next(t0 + 6_000))
        planner.onSent(clinical, ok = false, nowMs = t0 + 6_000)
        assertEquals(Stage.TAIL_WAIT, planner.stage)
    }

    @Test
    fun aRefusedHistoricalRequestIsTriedAgainAMinuteLaterAndGivenUpAfterThree() {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 900)
        planner.onLiveReading(1000, t0)
        val historical = Libre3BackfillCommand.historical(890)
        planner.onSent(historical, ok = false, nowMs = t0)
        assertNull(planner.next(t0 + 59_999))
        assertEquals(historical, planner.next(t0 + minute))
        planner.onSent(historical, ok = false, nowMs = t0 + minute)
        assertEquals(historical, planner.next(t0 + 2 * minute))
        planner.onSent(historical, ok = false, nowMs = t0 + 2 * minute)
        assertEquals(Stage.DONE, planner.stage)
        assertNull(planner.next(t0 + 60 * minute))
    }

    @Test
    fun theTailIsOnlyAskedForWhenASlotIsStillEmpty() {
        val planner = runToTail()
        // Everything from the gap start up to 17 minutes before the newest live reading is there.
        for (lifeCount in 901..1005) planner.onCovered(lifeCount)
        planner.onLiveReading(1022, t0 + 22 * minute)
        assertNull(planner.next(t0 + 22 * minute - 1))
        assertNull(planner.next(t0 + 22 * minute))
        assertEquals(Stage.DONE, planner.stage)
    }

    @Test
    fun anEmptySlotInTheTailBringsTheSecondHistoricalRequest() {
        val planner = runToTail()
        for (lifeCount in 901..1005) if (lifeCount != 975) planner.onCovered(lifeCount)
        planner.onLiveReading(1022, t0 + 22 * minute)
        assertEquals(22 * minute, planner.msUntilDue(t0))
        val tail = assertNotNull(planner.next(t0 + 22 * minute))
        assertEquals(Libre3BackfillCommand.historical(970), tail)
        planner.onSent(tail, ok = true, nowMs = t0 + 22 * minute)
        assertEquals(Stage.DONE, planner.stage)
        assertNull(planner.next(t0 + 60 * minute))
    }

    private fun runToTail(): Libre3BackfillPlanner {
        val planner = Libre3BackfillPlanner(lastStoredLifeCount = 900)
        planner.onLiveReading(1000, t0)
        planner.onSent(assertNotNull(planner.next(t0)), ok = true, nowMs = t0)
        val clinical = assertNotNull(planner.next(t0 + 1_500))
        planner.onSent(clinical, ok = true, nowMs = t0 + 1_500)
        assertEquals(Stage.TAIL_WAIT, planner.stage)
        return planner
    }
}
