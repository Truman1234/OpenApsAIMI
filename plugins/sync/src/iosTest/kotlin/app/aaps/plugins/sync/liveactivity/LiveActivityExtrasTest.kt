package app.aaps.plugins.sync.liveactivity

import app.aaps.core.data.model.TDD
import app.aaps.core.interfaces.aps.DkaStatusSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The rules and the JSON of the extra Live Activity values (TIR, TDD, eventual glucose, DKA). */
class LiveActivityExtrasTest {

    private val min = 60_000L
    private val settings = LiveActivitySettings(enabled = true, showChart = true, showIobCob = true, showLoop = true)

    // ---- TIR ----

    @Test
    fun tirCountsTheRangeWithBothEdgesIncluded() {
        val low = LiveActivityExtrasRules.TIR_LOW_MGDL
        val high = LiveActivityExtrasRules.TIR_HIGH_MGDL
        assertEquals(100, LiveActivityExtrasRules.tirPercent(listOf(low, high, 120.0)))
        assertEquals(50, LiveActivityExtrasRules.tirPercent(listOf(60.0, 120.0)))
        assertEquals(33, LiveActivityExtrasRules.tirPercent(listOf(60.0, 120.0, 250.0)))
    }

    @Test
    fun tirLeavesOutSensorErrorsAndNoValueGivesNull() {
        assertEquals(100, LiveActivityExtrasRules.tirPercent(listOf(38.0, 120.0, Double.NaN)))
        assertNull(LiveActivityExtrasRules.tirPercent(emptyList()))
        assertNull(LiveActivityExtrasRules.tirPercent(listOf(10.0, 38.9)))
    }

    @Test
    fun tirGradeFollowsTheConsensusTarget() {
        assertEquals("GOOD", LiveActivityExtrasRules.tirGrade(100))
        assertEquals("GOOD", LiveActivityExtrasRules.tirGrade(70))
        assertEquals("FAIR", LiveActivityExtrasRules.tirGrade(69))
        assertEquals("FAIR", LiveActivityExtrasRules.tirGrade(50))
        assertEquals("POOR", LiveActivityExtrasRules.tirGrade(49))
    }

    @Test
    fun eventualRangeUsesTheTirRangeWithEdgesInRange() {
        assertEquals("LOW", LiveActivityExtrasRules.eventualRange(39.0))
        assertEquals("IN_RANGE", LiveActivityExtrasRules.eventualRange(LiveActivityExtrasRules.TIR_LOW_MGDL))
        assertEquals("IN_RANGE", LiveActivityExtrasRules.eventualRange(LiveActivityExtrasRules.TIR_HIGH_MGDL))
        assertEquals("HIGH", LiveActivityExtrasRules.eventualRange(250.0))
    }

    @Test
    fun payloadCarriesTheChartRange() {
        val json = Json.parseToJsonElement(LiveActivityPayload.encode(state(), settings)).jsonObject
        assertEquals(LiveActivityExtrasRules.TIR_LOW_MGDL, json["chartLowMgdl"]!!.jsonPrimitive.double)
        assertEquals(LiveActivityExtrasRules.TIR_HIGH_MGDL, json["chartHighMgdl"]!!.jsonPrimitive.double)
    }

    // ---- TDD ----

    @Test
    fun tddUsesTheTotalOrBasalPlusBolus() {
        assertEquals(30.0, LiveActivityExtrasRules.tddTotal(TDD(timestamp = 0L, basalAmount = 10.0, bolusAmount = 5.0, totalAmount = 30.0)))
        assertEquals(15.0, LiveActivityExtrasRules.tddTotal(TDD(timestamp = 0L, basalAmount = 10.0, bolusAmount = 5.0, totalAmount = 0.0)))
        assertNull(LiveActivityExtrasRules.tddTotal(null))
    }

    // ---- Eventual glucose ----

    @Test
    fun eventualIsShownOnlyFromAFreshFullLoopRun() {
        val now = 100 * min
        assertEquals(112.0, LiveActivityExtrasRules.eventualMgdl(112.0, now - 5 * min, stoppedEarly = false, now = now))
        assertEquals(112.0, LiveActivityExtrasRules.eventualMgdl(112.0, now - 15 * min, stoppedEarly = false, now = now))
        assertNull(LiveActivityExtrasRules.eventualMgdl(112.0, now - 15 * min - 1, stoppedEarly = false, now = now))
        assertNull(LiveActivityExtrasRules.eventualMgdl(112.0, now - 5 * min, stoppedEarly = true, now = now))
        assertNull(LiveActivityExtrasRules.eventualMgdl(112.0, null, stoppedEarly = false, now = now))
        assertNull(LiveActivityExtrasRules.eventualMgdl(null, now, stoppedEarly = false, now = now))
        assertNull(LiveActivityExtrasRules.eventualMgdl(Double.NaN, now, stoppedEarly = false, now = now))
        // A phone whose loop drives the virtual pump only shadows the real loop.
        assertNull(LiveActivityExtrasRules.eventualMgdl(112.0, now - 5 * min, stoppedEarly = false, now = now, virtualPump = true))
        // A run "in the future" (clock moved back) is not trusted either.
        assertNull(LiveActivityExtrasRules.eventualMgdl(112.0, now + min, stoppedEarly = false, now = now))
    }

    // ---- DKA ----

    @Test
    fun dkaIsShownOnlyWhileRaised() {
        assertNull(LiveActivityExtrasRules.dkaShown(null))
        assertNull(LiveActivityExtrasRules.dkaShown(DkaStatusSnapshot("NONE", null, 0L)))
        assertEquals("WARNING", LiveActivityExtrasRules.dkaShown(DkaStatusSnapshot("WARNING", "r", 0L))?.risk)
        assertEquals("WATCH", LiveActivityExtrasRules.dkaShown(DkaStatusSnapshot("WATCH", "r", 0L))?.risk)
    }

    @Test
    fun dkaFromWarningIsShownEvenWithTheSwitchOff() {
        assertNull(LiveActivityExtrasRules.dkaShown(DkaStatusSnapshot("WATCH", "r", 0L), switchedOn = false))
        assertNull(LiveActivityExtrasRules.dkaShown(DkaStatusSnapshot("NONE", null, 0L), switchedOn = false))
        assertEquals("WARNING", LiveActivityExtrasRules.dkaShown(DkaStatusSnapshot("WARNING", "r", 0L), switchedOn = false)?.risk)
        assertEquals("CRITICAL", LiveActivityExtrasRules.dkaShown(DkaStatusSnapshot("CRITICAL", "r", 0L), switchedOn = false)?.risk)
    }

    // ---- JSON ----

    private fun state(): JsonObject = buildJsonObject { put("v", 1) }

    @Test
    fun payloadWithoutExtrasHasNoExtrasKey() {
        val json = Json.parseToJsonElement(LiveActivityPayload.encode(state(), settings)).jsonObject
        assertFalse("extras" in json)
        assertTrue(json["showChart"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun payloadCarriesTheExtrasInOrderWithLevelOnlyWhenSet() {
        val extras = listOf(
            LiveActivityExtra(LiveActivityExtra.Kind.DKA, "DKA", "Warning", "WARNING"),
            LiveActivityExtra(LiveActivityExtra.Kind.TIR, "TIR", "82%"),
        )
        val json = Json.parseToJsonElement(LiveActivityPayload.encode(state(), settings, extras)).jsonObject
        val array = json["extras"]!!.jsonArray
        assertEquals(2, array.size)
        val first = array[0].jsonObject
        assertEquals("DKA", first["kind"]!!.jsonPrimitive.content)
        assertEquals("Warning", first["text"]!!.jsonPrimitive.content)
        assertEquals("WARNING", first["level"]!!.jsonPrimitive.content)
        val second = array[1].jsonObject
        assertEquals("TIR", second["kind"]!!.jsonPrimitive.content)
        assertFalse("level" in second)
    }

    @Test
    fun newSettingsAreOffUnlessSet() {
        assertFalse(settings.showTir || settings.showTdd || settings.showEventual || settings.showDka)
    }
}
