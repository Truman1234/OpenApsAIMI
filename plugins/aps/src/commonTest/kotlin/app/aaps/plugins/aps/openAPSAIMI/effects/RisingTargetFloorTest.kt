package app.aaps.plugins.aps.openAPSAIMI.effects

import app.aaps.core.keys.DoubleKey
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The lowest target AIMI uses while glucose rises ([aimiRisingTargetFloor]) and the setting that can
 * raise it (`DoubleKey.OApsAIMIRisingTargetFloorMgdl`).
 */
class RisingTargetFloorTest {

    @Test
    fun the_default_keeps_the_built_in_floor() {
        assertEquals(0.0, DoubleKey.OApsAIMIRisingTargetFloorMgdl.defaultValue)
        assertEquals(90.0, aimiRisingTargetFloor(hourOfDay = 9, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = 0.0))
        assertEquals(70.0, aimiRisingTargetFloor(hourOfDay = 13, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = 0.0))
        assertEquals(70.0, aimiRisingTargetFloor(hourOfDay = 20, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = 0.0))
        assertEquals(90.0, aimiRisingTargetFloor(hourOfDay = 22, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = 0.0))
        assertEquals(110.0, aimiRisingTargetFloor(hourOfDay = 13, honeymoon = true, profileTargetMgdl = 110.0, userFloorMgdl = 0.0))
    }

    @Test
    fun a_set_floor_raises_the_built_in_floor_at_every_hour() {
        (0..23).forEach { hour ->
            assertEquals(100.0, aimiRisingTargetFloor(hour, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = 100.0))
        }
    }

    @Test
    fun a_set_floor_never_lowers_the_built_in_floor() {
        assertEquals(90.0, aimiRisingTargetFloor(hourOfDay = 9, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = 80.0))
        assertEquals(80.0, aimiRisingTargetFloor(hourOfDay = 13, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = 80.0))
        assertEquals(110.0, aimiRisingTargetFloor(hourOfDay = 13, honeymoon = true, profileTargetMgdl = 110.0, userFloorMgdl = 100.0))
    }

    @Test
    fun a_set_floor_stops_at_the_profile_target() {
        assertEquals(110.0, aimiRisingTargetFloor(hourOfDay = 9, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = 130.0))
        // A profile target under the built-in floor: the built-in floor still holds, as before.
        assertEquals(90.0, aimiRisingTargetFloor(hourOfDay = 9, honeymoon = false, profileTargetMgdl = 85.0, userFloorMgdl = 100.0))
    }

    @Test
    fun a_broken_value_keeps_the_built_in_floor() {
        assertEquals(90.0, aimiRisingTargetFloor(hourOfDay = 9, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = Double.NaN))
        assertEquals(90.0, aimiRisingTargetFloor(hourOfDay = 9, honeymoon = false, profileTargetMgdl = 110.0, userFloorMgdl = -5.0))
        // Without a usable profile target the set floor has no cap to stop at: keep the built-in floor.
        assertEquals(90.0, aimiRisingTargetFloor(hourOfDay = 9, honeymoon = false, profileTargetMgdl = Double.NaN, userFloorMgdl = 100.0))
    }
}
