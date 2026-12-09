package app.aaps.plugins.aps.openAPSAIMI.dka

import app.aaps.core.data.format.NumberFormat
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.utils.DecimalFormatter
import app.aaps.core.keys.interfaces.DoubleNonPreferenceKey
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.plugins.aps.openAPSAIMI.MapPreferences
import app.aaps.plugins.aps.openAPSAIMI.NoOpAapsLogger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AimiKetoneInputTest {

    private val preferences = MapPreferences()
    private val input = AimiKetoneInput(preferences, AnyText, PlainNumbers, NoOpAapsLogger)

    @Test
    fun `a value in mmol per liter is stored as it is, with its time`() {
        assertTrue(input.store(0.8, mgdl = false, nowMs = 1_000L))

        assertEquals(listOf<Pair<DoubleNonPreferenceKey, Double>>(AimiDkaDoubleStateKey.KetoneMmol to 0.8), preferences.doublePuts)
        assertEquals(1_000L, preferences.get(AimiDkaLongStateKey.KetoneTimestamp))
    }

    @Test
    fun `a value in mg per dL is stored in mmol per liter`() {
        assertTrue(input.store(16.0, mgdl = true, nowMs = 1_000L))

        assertEquals(16.0 / 10.41, preferences.doublePuts.single().second, 1e-9)
    }

    @Test
    fun `values outside 0 to 8 mmol per liter are refused and nothing is stored`() {
        assertFalse(input.store(8.1, mgdl = false, nowMs = 1_000L))
        assertFalse(input.store(84.0, mgdl = true, nowMs = 1_000L))
        assertFalse(input.store(-0.1, mgdl = false, nowMs = 1_000L))
        assertFalse(input.store(Double.NaN, mgdl = false, nowMs = 1_000L))

        assertTrue(preferences.doublePuts.isEmpty())
        assertEquals(0L, preferences.get(AimiDkaLongStateKey.KetoneTimestamp))
        assertNull(input.confirmationText(8.1, mgdl = false))
        assertNotNull(input.confirmationText(83.0, mgdl = true))
    }

    @Test
    fun `the unit follows the AIMI setting`() {
        assertFalse(input.unitMgdl)

        preferences.strings[AimiDkaStringKey.KetoneUnitChoice] = KetoneUnit.MGDL.name

        assertTrue(input.unitMgdl)
    }

    @Test
    fun `the last value counts for 4 hours, the same as in the DKA guard`() {
        val at = 1_000_000L
        assertEquals(0.8 to at, lastKetone(0.8, at, at + KETONE_VALIDITY_MS))
        assertNull(lastKetone(0.8, at, at + KETONE_VALIDITY_MS + 1))
        assertEquals(4 * 3_600_000L, KETONE_VALIDITY_MS)
    }

    @Test
    fun `no value was ever entered means no last value`() {
        assertNull(lastKetone(0.0, 0L, 1_000L))
        assertNull(input.lastValue(1_000L))
    }

    private object AnyText : TextResolver {
        override fun gs(ref: TextRef): String = "text"
        override fun gs(ref: TextRef, vararg args: Any?): String = "text"
        override fun gsNotLocalised(ref: TextRef): String = "text"
    }

    private object PlainNumbers : DecimalFormatter {
        override fun to0Decimal(value: Double): String = value.toString()
        override fun to0Decimal(value: Double, unit: String): String = value.toString()
        override fun to1Decimal(value: Double): String = value.toString()
        override fun to1Decimal(value: Double, unit: String): String = value.toString()
        override fun to2Decimal(value: Double): String = value.toString()
        override fun to2Decimal(value: Double, unit: String): String = value.toString()
        override fun to3Decimal(value: Double): String = value.toString()
        override fun to3Decimal(value: Double, unit: String): String = value.toString()
        override fun toPumpSupportedBolus(value: Double, bolusStep: Double): String = value.toString()
        override fun toPumpSupportedBolusWithUnits(value: Double, bolusStep: Double): String = value.toString()
        override fun toPumpSupportedBolusWithUnits(value: PumpInsulin, bolusStep: Double): String = value.cU.toString()
        override fun pumpSupportedBolusFormat(bolusStep: Double): NumberFormat = NumberFormat()
    }
}
