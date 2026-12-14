package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.model.TT
import app.aaps.core.interfaces.utils.Round
import kotlin.math.floor

// Pure helpers from Boost's `OpenAPSBoostPlugin` (Boost 6.3.3). The Android plugin keeps them in
// its companion object and at file level. Here they live on their own, so the shadow runner in AIMI
// and the tests can use them without the plugin. The code is unchanged, apart from Math.* calls
// that were replaced by Kotlin calls with the same result.

/**
 * implausible-TDD guard for dynamic ISF. Minimum blended TDD, as a fraction of the TDD the
 * user's own profile ISF implies via the 1800 rule (profileISF ~= 1800/TDD). Below this the insulin
 * history is treated as incomplete and dynamic ISF is NOT derived — the profile ISF is used instead.
 *
 * 0.35 is deliberately liberal. The fallback direction is safe (profileSens is the user's configured
 * value), so a false positive costs one cycle of dynamic responsiveness and nothing else, whereas a
 * false NEGATIVE paralyses dosing: a TDD far below implied gives a dynamic ISF many times the profile
 * ISF, and the loop delivers nothing. Every activation is logged (LTag.APS) and lands
 * in consoleError, so the true false-positive rate is auditable across the cohort before tightening.
 */
internal const val DYNISF_MIN_TDD_FRACTION = 0.35

/**
 * True when [tdd] is too low to be believed given what [profileSens] implies, so dynamic ISF must NOT
 * be derived from it. Extracted as a pure function so the guard is unit-testable independently of the
 * plugin's DI graph. Returns false when [profileSens] is non-positive (no reference to judge against —
 * fail OPEN there, because the existing `tdd > 0` check still applies downstream).
 */
internal fun tddImplausibleForProfile(tdd: Double, profileSens: Double): Boolean {
    if (profileSens <= 0.0) return false
    val impliedTdd = 1800.0 / profileSens
    return tdd < impliedTdd * DYNISF_MIN_TDD_FRACTION
}

internal object BoostSeams {
    /**
     * Clamp a learned minute-of-day to within ±[bandMin] of the configured minute-of-day, on the
     * 24h circle. Returns [configured] when [learned] is null (no/insufficient learned data). This
     * caps how far the learned sleep window can drift from the user's configured times — the safety
     * bound that, with the genuine-wake-only training in SleepHistoryTracker, stops the night-window
     * collapse (each night ratcheting the wake earlier).
     */
    internal fun clampToConfiguredBand(learned: Int?, configured: Int, bandMin: Int, allowEarlier: Boolean = true): Int {
        if (learned == null) return configured
        // signed circular delta in [-720, 719] (positive = learned is LATER than configured)
        val delta = ((learned - configured + 1440 + 720) % 1440) - 720
        // allowEarlier=false makes the nudge one-sided: learning may only move the bound LATER than the
        // configured time, never earlier. Used for night-END (wake), where moving earlier would lift
        // sleep protection before the user's own setting — the unsafe direction — and is a poor fit for a
        // highly-variable waker (learned point-mean sits early; real-time detection catches genuine early
        // wakes anyway). Night-START keeps the symmetric band (later-to-bed drift is expected + safe).
        val loBand = if (allowEarlier) -bandMin else 0
        val clamped = delta.coerceIn(loBand, bandMin)
        return ((configured + clamped) % 1440 + 1440) % 1440
    }

    /**
     * Night start for the detector. Without an HR feed the learned start may not move it earlier:
     * those sessions began on the clock fallback, not on observed sleep, so an early learned start
     * would reopen sleep during the evening.
     */
    internal fun effectiveNightStartMin(learned: Int?, configured: Int, bandMin: Int, hrFeedPresent: Boolean): Int =
        clampToConfiguredBand(learned, configured, bandMin, allowEarlier = hrFeedPresent)

    /**
     * Picks the sensitivity ratio that scales basal / targets / CR in determine_basal.
     * TDD-DynISF and traditional oref autosens are alternative adaptation mechanisms — never both:
     *  - useTdd ON  → the TDD model (isfResultRatio = 24H/7D) owns sensitivity.
     *  - useTdd OFF + autosensWhenNoTdd → traditional oref autosens drives it (the fix).
     *  - useTdd OFF + !autosensWhenNoTdd → isfResultRatio, which is 1.0 (or a temp-target ratio) now
     *    that the curve ratio is no longer produced without TDD (see reconcileSensitivitySettings).
     * variable_sens (the curve ISF) is a separate lever and is unaffected by this choice.
     */
    internal fun selectSensitivityRatio(
        useTdd: Boolean,
        autosensWhenNoTdd: Boolean,
        isfResultRatio: Double,
        orefAutosensRatio: Double
    ): Double = when {
        useTdd            -> isfResultRatio
        autosensWhenNoTdd -> orefAutosensRatio
        else              -> isfResultRatio
    }

    /** Sensitivity settings after [reconcileSensitivitySettings], with what was changed. */
    internal data class SensitivitySettings(
        val adjustSens: Boolean,
        val velocityPct: Double,
        val clearedAdjustSens: Boolean,
        val zeroedVelocity: Boolean,
        val restoredVelocity: Boolean
    ) {
        val changed: Boolean get() = clearedAdjustSens || zeroedVelocity || restoredVelocity
    }

    /**
     * Settings that must not be on together.
     *
     * Without TDD-based ISF there is no 24h/7D ratio, so "TDD sensitivity adjustment" fell back to
     * sensNormalTarget / variableSens, which is the DynISF curve at the current BG rather than a
     * sensitivity signal. determine_basal then treated it as autosens: at BG 130 it read 1.19 and
     * lowered the target from 104 to 97, on top of the curve already strengthening ISF, so the BG
     * level was counted twice in the dose. With TDD off, the adjustment is therefore forced off and
     * BG impact on ISF is set to 0, so profile ISF is used as is, which is what the TDD switch
     * describes. The adjustment is also cleared once when the engine first runs under V6 after V1.
     * When TDD-based ISF is switched on, BG impact is set back to [velocityOnPct] once, on that
     * transition only, so a value the user then chooses with TDD on is kept.
     */
    internal fun reconcileSensitivitySettings(
        useTdd: Boolean,
        adjustSens: Boolean,
        velocityPct: Double,
        switchedToV6: Boolean,
        tddJustEnabled: Boolean = false,
        velocityOnPct: Double = 100.0
    ): SensitivitySettings {
        val clearAdjust = adjustSens && (!useTdd || switchedToV6)
        val zeroVelocity = !useTdd && velocityPct != 0.0
        val restoreVelocity = useTdd && tddJustEnabled && velocityPct != velocityOnPct
        return SensitivitySettings(
            adjustSens = adjustSens && !clearAdjust,
            velocityPct = when {
                zeroVelocity    -> 0.0
                restoreVelocity -> velocityOnPct
                else            -> velocityPct
            },
            clearedAdjustSens = clearAdjust,
            zeroedVelocity = zeroVelocity,
            restoredVelocity = restoreVelocity
        )
    }

    /** True when TDD-based ISF is on now and was recorded off. No record ("") is not a transition. */
    internal fun isTddJustEnabled(lastUseTdd: String, useTdd: Boolean): Boolean =
        useTdd && lastUseTdd == false.toString()

    /**
     * ISF at target after autosens, for a static profile ISF. Stock oref divides the
     * profile ISF by the autosens ratio and uses the result for predictions and for the dose. Boost
     * builds every sensitivity from the ISF at target, so the ratio is applied there; applied later,
     * in determine_basal, it reached the current BGI and missed the dosing sensitivity. Not applied
     * with TDD-based ISF (TDD owns sensitivity), with the no-TDD autosens switch off, when a temp
     * target has set its own ratio (stock lets that replace autosens rather than stack), or for a
     * ratio that is not positive.
     */
    internal fun autosensAdjustedIsf(
        sensNormalTarget: Double,
        useTdd: Boolean,
        autosensWhenNoTdd: Boolean,
        tempTargetRatio: Double,
        orefAutosensRatio: Double
    ): Double =
        if (useTdd || !autosensWhenNoTdd || tempTargetRatio != 1.0 || orefAutosensRatio <= 0.0) sensNormalTarget
        else sensNormalTarget / orefAutosensRatio

    /** True on the first run under V6 when the engine last ran as V1, or has no record ("" counts as V1). */
    internal fun isSwitchToV6(lastEngineMode: String, v5Active: Boolean): Boolean =
        v5Active && lastEngineMode != ENGINE_MODE_V6

    /**
     * Whether the active TempTarget is the post-exercise recovery target Boost inserted, the only
     * one the hypo-rebound auto-cancel may remove. The check used to be the ACTIVITY
     * reason alone, which is also the reason AAPS gives a target set from its activity button, so
     * a high target set to sit out a rescue rebound was cancelled within one cycle and Boost
     * re-engaged: in the field it then gave a 2.175 U V6 shot at 192 mg/dL forty minutes after a
     * low of 44. Matching the start time Boost recorded at insert means a user's target is never
     * touched.
     */
    internal fun isBoostRecoveryTt(activeTtStartMs: Long?, activeTtReason: TT.Reason?, boostRecoveryTtStartMs: Long?): Boolean =
        activeTtStartMs != null && boostRecoveryTtStartMs != null &&
            activeTtReason == TT.Reason.ACTIVITY && activeTtStartMs == boostRecoveryTtStartMs

    internal const val ENGINE_MODE_V1 = "v1"
    internal const val ENGINE_MODE_V6 = "v6"

    /** Outcome of the V6-override dose caps: the dose to deliver plus the reason-line breadcrumb ("" when uncapped). */
    internal data class V6OverrideCaps(val dose: Double, val capNote: String)

    /**
     * V6-override dose caps (pure — unit-tested directly):
     *  - non-meal-state cap: in IDLE/OBSERVING/RECOVERING V6 never out-doses V1;
     *  - post-rescue meal-state cap: inside the post-rescue window
     *    (recentLowBG45Min < [DetermineBasalBoost.POST_RESCUE_LOW_THRESHOLD_MGDL]) the meal-state
     *    exemption is suppressed, so CONFIRMED/COMMITTED are ALSO capped at V1's would-dose.
     *
     * Pattern: severe hypo, unannounced rescue carbs, rebound. V6 CONFIRMED could deliver more than
     * V1's 45-min post-rescue tier guard allowed the base engine, because the meal-state exemption
     * discarded that restraint.
     *
     * DB backtest: 20.4% of meal-state cycles are post-rescue; 27% of the insulin this
     * cap removes sits directly ahead of a second low < 70 (vs 14-19% for every other lever
     * evaluated). Cost side: 10% genuine post-hypo meals, median 0.15U under-delivery, zero
     * double-dips. Verdict SHIP.
     *
     * WHY inherit V1 (alignment is load-bearing): the 75 mg/dL / 45-min window is deliberately the
     * SAME constant + source value as V1's post-rescue tier guard (DetermineBasalBoost Fix A v2),
     * so whenever this cap binds, v1WouldDose is by construction the hypo-restrained dose — the cap
     * inherits V1's restraint instead of inventing a second, divergent notion of "post-rescue".
     */
    internal fun applyV6OverrideCaps(
        inMealState: Boolean,
        inPostRescueWindow: Boolean,
        v5FinalDose: Double,
        v1WouldDose: Double,
        recentLowBG45Min: Double
    ): V6OverrideCaps {
        val dose = if (inMealState && !inPostRescueWindow) v5FinalDose else minOf(v5FinalDose, v1WouldDose)
        val capNote = when {
            dose >= v5FinalDose -> ""
            inMealState         -> ", post-rescue capped from ${Round.roundTo(v5FinalDose, 0.001)}U to V1's ${Round.roundTo(v1WouldDose, 0.001)}U (45-min low ${Round.roundTo(recentLowBG45Min, 1.0)})"
            else                -> ", non-meal-capped from ${Round.roundTo(v5FinalDose, 0.001)}U"
        }
        return V6OverrideCaps(dose, capNote)
    }

    /**
     * Whether Boost's tiers may run this cycle, before the temp-target and lie-in checks.
     *  - nightSleepPeriod: the night-mode period (toggle-dependent, as before).
     *  - inNightWindow: the configured night window as a clock fact, whatever the night-mode toggle
     *    says. With the toggle off the tiers previously ran all night with the
     *    detector reading SLEEPING.
     *  - v6Active && detectorSleeping: V6 stands down while SLEEPING, and the dose that replaced it
     *    was V1's tiered SMB. Closing the gate makes it base oref instead. Covers sleep outside the
     *    window (early nights, lie-ins).
     * The detector can only close the gate. It cannot reopen it inside the window, because a
     * batched heart-rate upload reads as a wake there (core-night AWAKE up to 48% of cycles by user).
     */
    internal fun boostGateOpen(nightSleepPeriod: Boolean, inNightWindow: Boolean, v6Active: Boolean, detectorSleeping: Boolean): Boolean =
        !nightSleepPeriod && !inNightWindow && !(v6Active && detectorSleeping)

    /** The sleep signals [calculateBoostActivity] uses, after the boundary-exit hold. */
    internal data class SleepSignals(
        val detectorSleeping: Boolean,
        val detectorAsleep: Boolean,
        val nightSleepPeriod: Boolean,
        val boundaryHold: Boolean
    )

    /** Minutes the sleep exclusions are held after a boundary exit: the detector's sleep hysteresis
     *  plus one five-minute cycle, the shortest time in which it can re-enter SLEEPING. */
    internal fun boundaryExitHoldMin(sleepHysteresisMin: Int): Int = sleepHysteresisMin.coerceAtLeast(0) + 5

    /**
     * Sleep signals with the boundary-exit hold (audit #18). The detector can enter
     * SLEEPING up to 90 min before the night window opens but holds it only from the window start,
     * so a pre-window sleep is ended by the boundary rule on the next cycle and re-entered after the
     * hysteresis. Each such exit left one cycle reading AWAKE, which opened the INACTIVE raise and,
     * for V1 users with sleep-driven night mode, the Boost gate. The same rule ends the lie-in in
     * the morning; holding there delays the gate by one hysteresis period, which is the
     * conservative direction. For [holdMin] minutes after a boundary exit the user is treated as
     * SLEEPING for the gate and the INACTIVE exclusion, and the night/sleep period is held where it
     * was sleep-driven (night mode and auto-by-sleep both on). Genuine wakes (steps, HR, resume)
     * are not held. The detector itself is unchanged.
     */
    internal fun sleepSignals(
        state: SleepStateDetector.SleepState,
        nightSleepPeriodRaw: Boolean,
        nightModeEnabled: Boolean,
        autoBySleep: Boolean,
        nowMs: Long,
        lastBoundaryExitMs: Long?,
        holdMin: Int
    ): SleepSignals {
        val sleeping = state == SleepStateDetector.SleepState.SLEEPING
        val hold = !sleeping && lastBoundaryExitMs != null &&
            nowMs >= lastBoundaryExitMs && nowMs - lastBoundaryExitMs < holdMin * 60_000L
        return SleepSignals(
            detectorSleeping = sleeping || hold,
            detectorAsleep = sleeping || state == SleepStateDetector.SleepState.PRE_SLEEP || hold,
            nightSleepPeriod = nightSleepPeriodRaw || (hold && nightModeEnabled && autoBySleep),
            boundaryHold = hold
        )
    }

    /**
     * Why the learned pre-meal target must not apply this cycle, or null when it may (
     * audit #8). The target lowers to 72 mg/dL in the hour before a learned meal time; it was
     * applying while asleep and under a user's own temp target. It applies only outside the
     * configured night window, with the detector neither SLEEPING nor PRE_SLEEP, with no temp
     * target active and outside the post-rescue window.
     */
    internal fun preMealTargetBlock(
        inNightWindow: Boolean,
        sleepState: SleepStateDetector.SleepState,
        tempTargetActive: Boolean,
        postRescueWindow: Boolean
    ): String? = when {
        inNightWindow -> "night window"
        sleepState == SleepStateDetector.SleepState.SLEEPING ||
            sleepState == SleepStateDetector.SleepState.PRE_SLEEP -> "asleep"
        tempTargetActive -> "temp target"
        postRescueWindow -> "post-rescue"
        else -> null
    }

    /** The meal-time learner records a session only when it starts outside the configured night
     *  window with the detector AWAKE. Overnight sessions in the field were rises
     *  without logged carbs, mostly while the detector read SLEEPING or PRE_SLEEP. */
    internal fun mealSessionRecordable(inNightWindow: Boolean, sleepState: SleepStateDetector.SleepState): Boolean =
        !inNightWindow && sleepState == SleepStateDetector.SleepState.AWAKE

    /** What the V6 primer's temp-basal route does with the base engine's temp. */
    internal enum class PrimerTbrAction { SKIP_PROTECTIVE, SUBSUMED, APPLY }

    /**
     * The temp the base engine leaves running this cycle: its own [baseRate] when it set one, else
     * the temp already running when it said "no temp required" (rate null), else null for
     * scheduled basal. (audit #10: reading only the returned rate missed a protective
     * zero temp V1 was keeping, and the primer replaced it.)
     */
    internal fun effectiveBaseTempRate(baseRate: Double?, currentTempRate: Double, currentTempDurationMin: Int): Double? =
        baseRate ?: if (currentTempDurationMin > 0) currentTempRate else null

    /** A protective low or zero temp always wins; a base temp at or above the primer subsumes it. */
    internal fun primerTbrAction(effectiveBaseRate: Double?, curBasal: Double, primerRate: Double): PrimerTbrAction = when {
        effectiveBaseRate != null && effectiveBaseRate < curBasal    -> PrimerTbrAction.SKIP_PROTECTIVE
        effectiveBaseRate != null && effectiveBaseRate >= primerRate -> PrimerTbrAction.SUBSUMED
        else                                                         -> PrimerTbrAction.APPLY
    }

    /**
     * The SMB Tier 8 (regular oref1) would size from the same inputs, rebuilt at the seam because
     * determine_basal returns only the tier that fired and has no register room for another field.
     * Mirrors DetermineBasalBoost: maxBolus from basal x the UAM minutes when IOB > -0.2 (else the
     * SMB minutes), rounded to 0.1 U; the dose is insulinReq / (100 / Boost_InsulinReq), floored to
     * the bolus increment. It omits Tier 8's own gates (G3 hold, post-rescue scaling, cumulative
     * cap), so callers take the lower of this and V1's would-dose, which carries them.
     */
    internal fun baseOrefSmb(
        insulinReq: Double,
        iob: Double,
        currentBasal: Double,
        maxUamSmbBasalMinutes: Int,
        maxSmbBasalMinutes: Int,
        boostInsulinReqPct: Double,
        bolusIncrement: Double
    ): Double {
        if (insulinReq <= 0.0 || boostInsulinReqPct <= 0.0 || bolusIncrement <= 0.0) return 0.0
        val minutes = if (iob > -0.2) maxUamSmbBasalMinutes else maxSmbBasalMinutes
        val maxBolus = boostRound(currentBasal * minutes / 60.0 * 10.0) / 10.0
        val roundSmbTo = 1.0 / bolusIncrement
        return floor(minOf(insulinReq / (100.0 / boostInsulinReqPct), maxBolus) * roundSmbTo) / roundSmbTo
    }

    /** The SMB to deliver when V6 is active but returned no decision (audit #9): V1's
     *  dose, capped at base oref, so a V6 failure cannot hand the pump a Boost tier dose. */
    internal fun v6UnavailableSmb(v1Units: Double?, orefSmb: Double): Double? =
        if (v1Units != null && v1Units > orefSmb) orefSmb else v1Units

    /**
     * The most a confirm-tranche release may add on this cycle (audit #1): what is left
     * of the maxIOB headroom and of the CONFIRMED per-cycle cap after the cycle's own dose. Both
     * bounds are what the confirm shot itself was held to, so the held remainder can never take a
     * cycle above a dose the engine would have been allowed to give in one go. Never negative.
     */
    internal fun trancheReleaseCeiling(cycleDoseU: Double, maxIobU: Double, iobU: Double, confirmedCapU: Double): Double =
        maxOf(0.0, minOf(maxIobU - iobU - cycleDoseU, confirmedCapU - cycleDoseU))

    // Target hard limits as Boost 6.1.2 applies them [mg/dL]. The 3.4 fork lowered the profile
    // limits to 72 mg/dL (upstream 80); AAPS 4.0 moved to ranges with an 80 mg/dL floor and a
    // 180.2 / 180.16 top. The engine keeps the 6.1.2 values so a profile or temp target is clamped
    // exactly as before.
    internal val BOOST_LIMIT_MIN_BG = 72.0..180.0
    internal val BOOST_LIMIT_MAX_BG = 72.0..200.0
    internal val BOOST_LIMIT_TARGET_BG = 72.0..200.0
    internal val BOOST_LIMIT_TEMP_MIN_BG = 72.0..180.0
    internal val BOOST_LIMIT_TEMP_MAX_BG = 72.0..270.0
    internal val BOOST_LIMIT_TEMP_TARGET_BG = 72.0..200.0
}


// ── V5/V6 exercise-input mapping (F2) ───────────────────────────────────────────────
// Pure top-level helpers so the live profile build's mapping is unit-testable. They MUST stay
// bit-identical to the retired V3MLG3 block (OpenAPSBoostV3MLG3Plugin.kt, `v5_exerciseActive =
// activityResult.activityState in setOf(...)` / `v5_inPostExerciseWindow =
// postExerciseRecoveryEnabled && now < recoveryWindowEnd`) — V5's consumers were calibrated
// against that mapping while V5 shadowed V4.4.1.

/**
 * Activity states that count as "exercising" for V5/V6 ([OapsProfileBoost.v5_exerciseActive]).
 * Consumed by MealSignalScore's notExercisingTerm and MealHypothesis' fastConfirm !exercising gate.
 * NOTE: includes "STRESS" (as V3MLG3 did) — a high-HR no-steps state should damp meal confirmation
 * just like exercise. Distinct from the plugin's post-exercise `exerciseStateSet`, which
 * deliberately EXCLUDES "STRESS" (stress shouldn't start a recovery window).
 */
internal val V5_EXERCISE_STATES = setOf(
    "ACTIVE", "VIGOROUS_AEROBIC", "MODERATE_AEROBIC", "LIGHT_AEROBIC", "RESISTANCE", "STRESS"
)

/** [OapsProfileBoost.v5_exerciseActive] from V1's activity classification. */
internal fun v5ExerciseActive(activityState: String): Boolean = activityState in V5_EXERCISE_STATES

/**
 * [OapsProfileBoost.v5_inPostExerciseWindow] — true while the post-exercise recovery window is
 * open. Feeds V5's AggressionBudget post-exercise damper (postExerciseRecoveryModifier).
 */
internal fun v5InPostExerciseWindow(postExerciseRecoveryEnabled: Boolean, nowMs: Long, recoveryWindowEndMs: Long): Boolean =
    postExerciseRecoveryEnabled && nowMs < recoveryWindowEndMs

// ── Activity classification ─────────────────────────────────────────────────────────
// Pure so the gate's reach can be tested: before this date the whole block ran only while the Boost
// gate was open, so closing the gate at night also removed the exercise profile reduction and the
// raised activity target (audit #11, a regression from the overnight gate fix).

/** Everything [classifyBoostActivity] reads. Step and HR inputs are this cycle's. */
internal data class BoostActivityInputs(
    /** The Boost gate. Gates only the INACTIVE raise, the one outcome here that adds insulin. */
    val raiseGateOpen: Boolean,
    /** Steps above any of the configured activity thresholds. */
    val isActive: Boolean,
    /** HR classification, or null when HR integration is off or no usable HR was found (none, or stuck). */
    val hr: HrActivityCalculator.HrClassificationResult?,
    val hrIntegrationEnabled: Boolean,
    val hrStressDetection: Boolean,
    /** [StepFeed.inactivityEligible]: live feed, few steps, profile at 100%, and not asleep or overnight. */
    val inactivityEligible: Boolean,
    val stepsAvailable: Boolean,
    val tempTargetSet: Boolean,
    val profilePercent: Int,
    val activityPct: Double,
    val inactivityPct: Double,
    val minBg: Double,
    val maxBg: Double,
    val targetBg: Double,
    val recentSteps60Min: Int,
    val inactivitySteps: Int,
)

/** Result of [classifyBoostActivity]: the activity state, the profile percentage and the targets. */
internal data class BoostActivityClassification(
    val state: String,
    val profileSwitch: Int,
    val minBg: Double,
    val maxBg: Double,
    val targetBg: Double,
    val debug: String,
)

private const val ACTIVITY_BG_TARGET = 150.0
private const val RAISED_BG_TARGET = 160.0

/**
 * Classifies the cycle's activity from steps and, when integrated, heart rate. Exercise, resistance,
 * stress and elevated-HR handling lower the profile or raise the target and run whatever the gate
 * says. The INACTIVE raise (profile to inactivityPct) adds insulin, so it needs all of: the gate open,
 * [BoostActivityInputs.inactivityEligible], and, with HR integration on, positive HR evidence of rest
 * (see [HrActivityCalculator.inactivityRaiseBlockedByHr]).
 */
internal fun classifyBoostActivity(i: BoostActivityInputs): BoostActivityClassification {
    val debug = StringBuilder()
    var minBg = i.minBg
    var maxBg = i.maxBg
    var targetBg = i.targetBg
    var profile = i.profilePercent
    val state: String
    val hr = i.hr

    fun raiseTarget(t: Double) {
        if (!i.tempTargetSet) {
            minBg = t
            maxBg = t
            targetBg = t
        }
    }

    if (hr != null) debug.append("\nHR: ${hr.debugInfo}")

    if (i.isActive) {
        when (hr?.exerciseState) {
            HrActivityCalculator.ExerciseState.VIGOROUS_AEROBIC -> {
                // High intensity aerobic: reduce profile more (activityPct - 10, min 50%), raise target
                state = "VIGOROUS_AEROBIC"
                if (profile == 100) profile = (i.activityPct - 10.0).coerceAtLeast(50.0).toInt()
                raiseTarget(ACTIVITY_BG_TARGET)
                debug.append("\nVigorous aerobic (HR ${hr.averageHrBpm?.let { boostFmt0(it) } ?: "null"} bpm, ${hr.hrZone.label}) → profile ${profile}%, target $targetBg")
            }
            HrActivityCalculator.ExerciseState.RESISTANCE -> {
                // Resistance exercise: raise target BG but do NOT reduce profile (acute BG rise, delayed hypo risk)
                state = "RESISTANCE"
                raiseTarget(RAISED_BG_TARGET)
                debug.append("\nResistance exercise (HR ${hr.averageHrBpm?.let { boostFmt0(it) } ?: "null"} bpm, ${hr.hrZone.label}) → profile unchanged at ${profile}%, target $targetBg")
            }
            null, HrActivityCalculator.ExerciseState.MODERATE_AEROBIC,
            HrActivityCalculator.ExerciseState.LIGHT_AEROBIC -> {
                state = "ACTIVE"
                if (profile == 100) profile = i.activityPct.toInt()
                raiseTarget(ACTIVITY_BG_TARGET)
                debug.append("\nActivity detected → profile ${profile}%, target $targetBg")
            }
            else -> {
                // HR signal contradicts steps (LOW confidence): fall back to step-only ACTIVE
                state = "ACTIVE"
                if (profile == 100) profile = i.activityPct.toInt()
                raiseTarget(ACTIVITY_BG_TARGET)
                debug.append("\nActivity detected (HR inconclusive: ${hr.exerciseState}) → profile ${profile}%, target $targetBg")
            }
        }
    } else if (i.inactivityEligible) {
        if (i.hrIntegrationEnabled && HrActivityCalculator.inactivitySuppressedByElevatedHr(hr)) {
            // zone >= 3 with low steps is probable non-step exercise (cycling, rowing,
            // resistance). Suppress the raise and raise the target instead.
            state = "RESISTANCE"
            raiseTarget(RAISED_BG_TARGET)
            debug.append("\nInactivity SUPPRESSED (HR ${hr?.hrZone?.label} elevated, 60m steps ${i.recentSteps60Min}) → target $targetBg, profile unchanged")
        } else if (i.hrStressDetection && hr?.exerciseState == HrActivityCalculator.ExerciseState.STRESS &&
            hr.confidence != HrActivityCalculator.Confidence.LOW
        ) {
            state = "STRESS"
            raiseTarget(RAISED_BG_TARGET)
            debug.append("\nStress/illness (HR ${hr.averageHrBpm?.let { boostFmt0(it) } ?: "null"} bpm, ${hr.hrZone.label}, no movement) → target $targetBg, profile unchanged")
        } else if (i.hrIntegrationEnabled && HrActivityCalculator.inactivityRaiseBlockedByHr(hr)) {
            // Zone 2 (easy cycling, rowing) is not sedentary, and with HR integration on, no usable HR
            // is not evidence of rest either. Withhold the raise; leave target and profile as they are.
            state = if (hr == null) "HR_UNAVAILABLE" else "HR_ELEVATED"
            debug.append(
                if (hr == null) "\nInactivity raise WITHHELD (HR integration on, no usable HR, 60m steps ${i.recentSteps60Min}) → profile unchanged"
                else "\nInactivity raise WITHHELD (HR ${hr.hrZone.label}, 60m steps ${i.recentSteps60Min}) → profile unchanged"
            )
        } else if (!i.raiseGateOpen) {
            state = "normal"
            debug.append("\nInactivity raise WITHHELD (Boost gate closed) → profile unchanged")
        } else {
            state = "INACTIVE"
            profile = i.inactivityPct.toInt()
            debug.append("\nInactivity detected (60m steps ${i.recentSteps60Min} < ${i.inactivitySteps}) → profile ${profile}%")
        }
    } else if (i.hrIntegrationEnabled && hr?.exerciseState == HrActivityCalculator.ExerciseState.RESISTANCE &&
        hr.confidence != HrActivityCalculator.Confidence.LOW
    ) {
        // HR-only resistance detection (steps don't detect this)
        state = "RESISTANCE"
        raiseTarget(RAISED_BG_TARGET)
        debug.append("\nResistance (HR-only, ${hr.hrZone.label}) → target $targetBg, profile unchanged")
    } else if (i.hrStressDetection && hr?.exerciseState == HrActivityCalculator.ExerciseState.STRESS &&
        hr.confidence != HrActivityCalculator.Confidence.LOW
    ) {
        state = "STRESS"
        raiseTarget(RAISED_BG_TARGET)
        debug.append("\nStress (HR-only, ${hr.hrZone.label}) → target $targetBg, profile unchanged")
    } else if (!i.stepsAvailable) {
        // F1: feed dark and no HR-only classification fired. Profile stays 100%.
        state = "steps-unknown"
        debug.append("\nActivity: steps-unknown (feed unavailable — no INACTIVE, profile unchanged)")
    } else {
        state = "normal"
        debug.append("\nActivity: normal (no adjustment)")
    }
    return BoostActivityClassification(state, profile, minBg, maxBg, targetBg, debug.toString())
}
