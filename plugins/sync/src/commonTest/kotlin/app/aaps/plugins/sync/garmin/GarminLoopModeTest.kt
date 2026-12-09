package app.aaps.plugins.sync.garmin

import app.aaps.core.data.model.RM
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GarminLoopModeTest {

    @Test
    fun loopModesHaveNoDuration() {
        assertEquals(GarminLoopMode.Decision(RM.Mode.OPEN_LOOP, 0), GarminLoopMode.decide("OPEN_LOOP", "60"))
        assertEquals(GarminLoopMode.Decision(RM.Mode.CLOSED_LOOP, 0), GarminLoopMode.decide(" closed_loop ", null))
        assertEquals(GarminLoopMode.Decision(RM.Mode.CLOSED_LOOP_LGS, 0), GarminLoopMode.decide("CLOSED_LOOP_LGS", null))
        assertEquals(GarminLoopMode.Decision(RM.Mode.RESUME, 0), GarminLoopMode.decide("RESUME", null))
    }

    @Test
    fun suspendKeepsAValidDurationElseUsesTheDefault() {
        assertEquals(GarminLoopMode.Decision(RM.Mode.SUSPENDED_BY_USER, 120), GarminLoopMode.decide("SUSPENDED_BY_USER", "120"))
        assertEquals(GarminLoopMode.Decision(RM.Mode.SUSPENDED_BY_USER, 60), GarminLoopMode.decide("SUSPENDED_BY_USER", null))
        assertEquals(GarminLoopMode.Decision(RM.Mode.SUSPENDED_BY_USER, 60), GarminLoopMode.decide("SUSPENDED_BY_USER", "0"))
        assertEquals(GarminLoopMode.Decision(RM.Mode.SUSPENDED_BY_USER, 60), GarminLoopMode.decide("SUSPENDED_BY_USER", "601"))
        assertEquals(GarminLoopMode.Decision(RM.Mode.SUSPENDED_BY_USER, 60), GarminLoopMode.decide("SUSPENDED_BY_USER", "x"))
    }

    @Test
    fun otherModesAreRejected() {
        assertNull(GarminLoopMode.decide(null, null))
        assertNull(GarminLoopMode.decide("", null))
        assertNull(GarminLoopMode.decide("DISCONNECTED_PUMP", "60"))
        assertNull(GarminLoopMode.decide("SUPER_BOLUS", null))
        assertNull(GarminLoopMode.decide("SUSPENDED_BY_PUMP", null))
        assertNull(GarminLoopMode.decide("lunch", null))
    }

    @Test
    fun jsonAnswers() {
        assertEquals("{\"ok\":true,\"mode\":\"OPEN_LOOP\"}", GarminLoopMode.json(true, null, "OPEN_LOOP"))
        assertEquals("{\"ok\":false,\"error\":\"key\"}", GarminLoopMode.json(false, "key"))
    }
}
