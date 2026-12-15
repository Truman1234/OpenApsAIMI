package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.GlucoseStatusSMB
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.profile.ProfileUtil
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.jupiter.api.Test
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The shadow engine runs Boost end to end on plain inputs. These tests check that a cycle completes,
 * that the summary is written, and that the basic safety direction holds (no SMB when low and falling).
 */
class BoostShadowEngineTest {

    // 12:00 UTC on 2026-12-14, outside the default night window in any European time zone.
    private val now = 1_797_249_600_000L

    private fun engine(): BoostShadowEngine {
        val profileUtil = mock<ProfileUtil>()
        whenever(profileUtil.units).thenReturn(GlucoseUnit.MGDL)
        whenever(profileUtil.fromMgdlToStringInUnits(anyOrNull(), anyOrNull())).thenReturn("0")
        return BoostShadowEngine(profileUtil, mock<AAPSLogger>())
    }

    private fun iob(iob: Double): Array<IobTotal> {
        val zt = IobTotal(time = now, iob = iob, activity = 0.0)
        return Array(48) { i -> IobTotal(time = now + i * 5 * 60_000L, iob = iob, activity = 0.0, lastBolusTime = now - 3_600_000L, iobWithZeroTemp = zt) }
    }

    private fun input(bg: Double, delta: Double, iobNow: Double = 0.5) = BoostShadowInput(
        nowMs = now,
        glucoseStatus = GlucoseStatusSMB(glucose = bg, delta = delta, shortAvgDelta = delta, longAvgDelta = delta / 2, date = now),
        currentTemp = CurrentTemp(duration = 0, rate = 0.0, minutesrunning = 0),
        iobArray = iob(iobNow),
        mealData = MealData(),
        orefAutosensRatio = 1.0,
        microBolusAllowed = true,
        flatBGsDetected = false,
        profileIsfMgdl = 45.0,
        profilePercent = 100,
        profileMinBg = 100.0,
        profileMaxBg = 100.0,
        profileTargetBg = 100.0,
        tempTargetMinBg = null,
        tempTargetMaxBg = null,
        tempTargetBg = null,
        carbRatio = 10.0,
        insulinPeakMin = 55,
        currentBasal = 1.0,
        maxDailyBasal = 1.2,
        maxBasal = 4.0,
        maxIob = 8.0,
        bolusIncrement = 0.05,
        skipNeutralTemps = false,
        maxDailySafetyMultiplier = 3.0,
        currentBasalSafetyMultiplier = 4.0,
        lgsThresholdMgdl = 65,
        enableUam = true,
        smbInterval = 3,
        enableSmbWithCob = true,
        enableSmbWithTempTarget = true,
        allowSmbWithHighTempTarget = false,
        enableSmbAlways = true,
        enableSmbAfterCarbs = true,
        maxSmbBasalMinutes = 30,
        maxUamSmbBasalMinutes = 30,
        carbsReqThreshold = 1,
        autosensMax = 1.2,
        autosensMin = 0.7,
        halfBasalExerciseTarget = 160,
        exerciseMode = false,
        maxCob = 120,
        remainingCarbsCap = 90,
        a52RiskEnable = false,
        outUnits = "mg/dl",
        tdd = BoostTddInputs(tdd7D = 40.0, tdd1D = 40.0, tddLast24H = 40.0, tddLast4H = 40.0 / 6, tddLast8to4H = 40.0 / 6),
        recentBg = (0 until 12).map { k -> BoostBgPoint(now - (11 - k) * 5 * 60_000L, bg - (11 - k) * delta) },
        recentSmbVolume60Min = 0.0,
        timeSinceLastSmbMin = 720.0,
        steps5Min = 0,
        steps15Min = 0,
        steps30Min = 0,
        steps60Min = 0,
        stepsAgeMs = null,
        mealAnnounced = false,
        profileSwitched = false,
        pumpDisconnected = false,
        loopSuspended = false,
    )

    @Test fun `a cycle completes and writes a summary with Boost's own ISF`() {
        val r = engine().run(input(bg = 160.0, delta = 6.0))
        assertWithMessage(r.fullReason).that(r.summary).startsWith("Boost shadow: SMB ")
        assertThat(r.wouldSmbU).isAtLeast(0.0)
        // TDD 40 gives an ISF at target of about 1800 / (40 * ln(99/75 + 1)), not the profile ISF 45.
        assertThat(r.isf.profileFallback).isFalse()
        assertThat(r.isf.sensNormalTarget).isNotEqualTo(45.0)
    }

    @Test fun `no SMB when glucose is low and falling`() {
        val r = engine().run(input(bg = 68.0, delta = -4.0))
        assertWithMessage(r.fullReason).that(r.wouldSmbU).isEqualTo(0.0)
    }

    @Test fun `a failed SMB history read counts as the cumulative cap reached`() {
        val r = engine().run(input(bg = 180.0, delta = 8.0).copy(recentSmbVolume60Min = null))
        assertWithMessage(r.fullReason).that(r.wouldSmbU).isEqualTo(0.0)
    }
}
