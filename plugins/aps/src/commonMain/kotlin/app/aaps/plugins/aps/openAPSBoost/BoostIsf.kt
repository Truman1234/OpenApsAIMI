package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.interfaces.utils.Round
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** The insulin totals Boost's own ISF is built from. Null means the value is not known. */
internal data class BoostTddInputs(
    val tdd7D: Double?,
    val tdd1D: Double?,
    val tddLast24H: Double?,
    val tddLast4H: Double?,
    val tddLast8to4H: Double?,
)

/** Result of [calculateBoostIsf]. The values go into `OapsProfileBoost`. */
internal data class BoostIsfResult(
    val sensNormalTarget: Double,
    val variableSens: Double,
    val bgCapped: Double,
    val insulinDivisor: Int,
    val dynIsfVelocity: Double,
    val ratio: Double,
    val tdd: Double,
    /** True when the TDD was too low to trust and the profile ISF was used. */
    val profileFallback: Boolean,
    val isfDebug: String = "",
)

/**
 * Boost's own ISF (TDD-based dynamic ISF), from `OpenAPSBoostPlugin.calculateBoostIsf` in Boost 6.3.3.
 *
 * The maths is unchanged. Only the inputs changed: the TDD values and the settings are passed in
 * instead of being read from the TDD calculator and the preferences, so the function is pure and can
 * be tested. The volume-weighted TDD shadow of Boost is not ported, because it only writes a log line.
 *
 * All BG values are in mg/dL.
 */
internal fun calculateBoostIsf(
    profileSens: Double,
    profilePercent: Int,
    targetBg: Double,
    insulinDivisor: Int,
    glucoseValue: Double,
    isTempTarget: Boolean,
    orefAutosensRatio: Double,
    autosensMax: Double,
    autosensMin: Double,
    halfBasalTarget: Double,
    tddInputs: BoostTddInputs,
    settings: BoostSettings,
): BoostIsfResult {
    // With TDD off, BG has no impact on ISF and there is no sensitivity adjustment.
    val useTdd = settings.useTdd
    val velocity = if (useTdd) settings.dynIsfVelocityPct / 100.0 else 0.0
    val bgCap = settings.dynIsfBgCapMgdl
    val bgNormalTarget = settings.dynIsfNormalTargetMgdl

    val globalScale = 100.0 / profilePercent.toDouble()

    var sensNormalTarget = profileSens
    var ratio = 1.0
    var tdd = 0.0
    var profileFallback = false
    val bgCurrent = if (glucoseValue > bgCap) bgCap + ((glucoseValue - bgCap) / 3.0) else glucoseValue

    val debug = StringBuilder()
    val adjustSens = useTdd && settings.adjustSensitivity

    if (useTdd) {
        val tdd7D = tddInputs.tdd7D
        val tdd1D = tddInputs.tdd1D
        val tddLast24H = tddInputs.tddLast24H
        val tddLast4H = tddInputs.tddLast4H
        val tddLast8to4H = tddInputs.tddLast8to4H

        debug.append("TDD data: 7D=${tdd7D?.let { Round.roundTo(it, 0.1) } ?: "null"}")
        debug.append(" | 1D=${tdd1D?.let { Round.roundTo(it, 0.1) } ?: "null"}")
        debug.append(" | 24H=${tddLast24H?.let { Round.roundTo(it, 0.1) } ?: "null"}")
        debug.append(" | 4H=${tddLast4H?.let { Round.roundTo(it, 0.1) } ?: "null"}")
        debug.append(" | 8-4H=${tddLast8to4H?.let { Round.roundTo(it, 0.1) } ?: "null"}")

        // All parts are needed, as in standard DynISF.
        if (tdd7D != null && tdd1D != null && tddLast24H != null && tddLast4H != null && tddLast8to4H != null && tdd7D > 0) {
            val tddWeightedFromLast8H = ((1.4 * tddLast4H) + (0.6 * tddLast8to4H)) * 3
            debug.append("\nWeighted8H=${Round.roundTo(tddWeightedFromLast8H, 0.1)} (4H×1.4 + 8-4H×0.6)×3")

            if (tddWeightedFromLast8H < (0.75 * tdd7D)) {
                // Recent use is well below the 7-day mean: pull the 7-day mean down before the blend.
                val adjusted7D = tddWeightedFromLast8H + ((tddWeightedFromLast8H / tdd7D) * (tdd7D - tddWeightedFromLast8H))
                tdd = (adjusted7D * 0.34) + (tdd1D * 0.33) + (tddWeightedFromLast8H * 0.33)
                debug.append("\nW8H < 75% of 7D → adjusted7D=${Round.roundTo(adjusted7D, 0.1)} (7D ${Round.roundTo(tdd7D, 0.1)} pulled toward W8H)")
            } else {
                tdd = (tddWeightedFromLast8H * 0.33) + (tdd7D * 0.34) + (tdd1D * 0.33)
                debug.append("\nStandard blend (W8H×.33 + 7D×.34 + 1D×.33)")
            }
            debug.append("\nBlended TDD=${Round.roundTo(tdd, 0.1)}")

            val dynIsfAdjust = settings.dynIsfAdjustmentFactorPct.toDouble().coerceIn(1.0, 300.0)
            tdd *= dynIsfAdjust / 100.0
            debug.append("\nFinal TDD=${Round.roundTo(tdd, 0.1)} (adj factor ${dynIsfAdjust.toInt()}%)")

            val logTerm = ln((bgNormalTarget / insulinDivisor) + 1.0)
            // Guard against a TDD that is too low to be true (incomplete insulin history). Then the
            // profile ISF is used, which is the safe direction.
            val impliedTdd = if (profileSens > 0) 1800.0 / profileSens else 0.0
            val tddImplausible = tddImplausibleForProfile(tdd, profileSens)
            if (tddImplausible) {
                profileFallback = true
                debug.append(
                    "\n⚠ dynISF=PROFILE-FALLBACK: TDD ${Round.roundTo(tdd, 0.1)} U/day is below " +
                        "${Round.roundTo(impliedTdd * DYNISF_MIN_TDD_FRACTION, 0.1)} " +
                        "(${(DYNISF_MIN_TDD_FRACTION * 100).toInt()}% of the ${Round.roundTo(impliedTdd, 0.1)} " +
                        "implied by profile ISF ${Round.roundTo(profileSens, 0.1)}); using profile ISF this cycle"
                )
            }
            if (tdd > 0 && logTerm > 0 && !tddImplausible) {
                sensNormalTarget = 1800.0 / (tdd * logTerm)
                sensNormalTarget *= globalScale
                debug.append("\nTDD ISF at target: ${Round.roundTo(sensNormalTarget, 0.1)} mg/dl/U (profile was ${Round.roundTo(profileSens, 0.1)})")

                if (adjustSens && tddLast24H > 0) {
                    ratio = max(min(tddLast24H / tdd7D, autosensMax), autosensMin)
                    sensNormalTarget /= ratio
                    debug.append("\nSens ratio: ${Round.roundTo(ratio, 0.01)} (24H/7D = ${Round.roundTo(tddLast24H, 0.1)}/${Round.roundTo(tdd7D, 0.1)}) → ISF=${Round.roundTo(sensNormalTarget, 0.1)}")
                }
            } else if (!tddImplausible) {
                debug.append("\n⚠ TDD calculation produced invalid values (tdd=$tdd, logTerm=$logTerm) — using profile ISF")
            }
        } else {
            debug.append("\n⚠ TDD data incomplete — using profile ISF")
        }
    } else {
        debug.append("TDD-based ISF: disabled (using profile ISF ${Round.roundTo(profileSens, 0.1)})")
    }

    // Temp target sensitivity adjustment
    if (isTempTarget && ((settings.highTtRaisesSens && targetBg > bgNormalTarget) || (settings.lowTtLowersSens && targetBg < bgNormalTarget))) {
        val c = halfBasalTarget - bgNormalTarget
        if (c * (c + targetBg - bgNormalTarget) > 0.0) {
            ratio = c / (c + targetBg - bgNormalTarget)
            ratio = max(min(ratio, autosensMax), autosensMin)
            sensNormalTarget /= ratio
            debug.append("\nTT adjustment: ratio=${Round.roundTo(ratio, 0.01)} → ISF=${Round.roundTo(sensNormalTarget, 0.1)}")
        }
    }

    val autosensSens = BoostSeams.autosensAdjustedIsf(
        sensNormalTarget = sensNormalTarget,
        useTdd = useTdd,
        autosensWhenNoTdd = settings.autosensWhenNoTdd,
        tempTargetRatio = ratio,
        orefAutosensRatio = orefAutosensRatio
    )
    if (autosensSens != sensNormalTarget) {
        debug.append("\nAutosens: ratio=${Round.roundTo(orefAutosensRatio, 0.01)} → ISF at target ${Round.roundTo(sensNormalTarget, 0.1)} to ${Round.roundTo(autosensSens, 0.1)}")
        sensNormalTarget = autosensSens
    }

    // variable_sens with the log formula
    val sbg = ln((bgCurrent / insulinDivisor) + 1.0)
    val scaler = ln((bgNormalTarget / insulinDivisor) + 1.0) / sbg
    val variableSens = sensNormalTarget * (1 - (1 - scaler) * velocity)

    debug.append("\nVariable ISF at BG ${Round.roundTo(glucoseValue, 1.0)}: ${Round.roundTo(variableSens, 0.1)} (velocity=${Round.roundTo(velocity * 100, 1.0)}%)")

    return BoostIsfResult(
        sensNormalTarget = Round.roundTo(sensNormalTarget, 0.1),
        variableSens = Round.roundTo(variableSens, 0.1),
        bgCapped = bgCurrent,
        insulinDivisor = insulinDivisor,
        dynIsfVelocity = velocity,
        ratio = Round.roundTo(ratio, 0.01),
        tdd = tdd,
        profileFallback = profileFallback,
        isfDebug = debug.toString()
    )
}

/**
 * Insulin divisor from the insulin peak time, as Boost computes it: the peak is clamped to 30-75 min,
 * then (90 - peak) + 30 below a peak of 60 min, else (90 - peak) + 40.
 */
internal fun boostInsulinDivisor(insulinPeakMin: Int): Int {
    val peak = insulinPeakMin.coerceIn(30, 75)
    return if (peak < 60) (90 - peak) + 30 else (90 - peak) + 40
}
