package app.aaps.plugins.aps.openAPSBoost

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import kotlin.math.ln

class BoostIsfTest {

    private fun isf(
        tdd: BoostTddInputs,
        profileSens: Double = 50.0,
        bg: Double = 99.0,
        settings: BoostSettings = BoostSettings(),
    ) = calculateBoostIsf(
        profileSens = profileSens,
        profilePercent = 100,
        targetBg = 99.0,
        insulinDivisor = 75,
        glucoseValue = bg,
        isTempTarget = false,
        orefAutosensRatio = 1.0,
        autosensMax = 1.2,
        autosensMin = 0.7,
        halfBasalTarget = 160.0,
        tddInputs = tdd,
        settings = settings
    )

    private val steady = BoostTddInputs(tdd7D = 40.0, tdd1D = 40.0, tddLast24H = 40.0, tddLast4H = 40.0 / 6, tddLast8to4H = 40.0 / 6)

    @Test fun `steady TDD gives the 1800 rule ISF at target`() {
        val r = isf(steady)
        // W8H = (1.4 + 0.6) * 40/6 * 3 = 40, so the blend is 40.
        assertThat(r.tdd).isWithin(1e-9).of(40.0)
        val expected = 1800.0 / (40.0 * ln(99.0 / 75 + 1.0))
        assertThat(r.sensNormalTarget).isWithin(0.051).of(expected)
        assertThat(r.profileFallback).isFalse()
        // At the normal target the variable ISF equals the ISF at target.
        assertThat(r.variableSens).isWithin(0.051).of(expected)
    }

    @Test fun `higher BG gives a stronger (lower) ISF`() {
        val r = isf(steady, bg = 180.0)
        assertThat(r.variableSens).isLessThan(r.sensNormalTarget)
    }

    @Test fun `TDD far below what the profile implies falls back to profile ISF`() {
        val low = BoostTddInputs(tdd7D = 3.0, tdd1D = 3.0, tddLast24H = 3.0, tddLast4H = 0.5, tddLast8to4H = 0.5)
        val r = isf(low, profileSens = 50.0)
        assertThat(r.profileFallback).isTrue()
        assertThat(r.sensNormalTarget).isEqualTo(50.0)
    }

    @Test fun `missing TDD part uses profile ISF`() {
        val r = isf(steady.copy(tddLast4H = null))
        assertThat(r.sensNormalTarget).isEqualTo(50.0)
        assertThat(r.profileFallback).isFalse()
    }

    @Test fun `insulin divisor follows the peak time`() {
        assertThat(boostInsulinDivisor(45)).isEqualTo(75)
        assertThat(boostInsulinDivisor(75)).isEqualTo(55)
        assertThat(boostInsulinDivisor(10)).isEqualTo(90)
    }
}
