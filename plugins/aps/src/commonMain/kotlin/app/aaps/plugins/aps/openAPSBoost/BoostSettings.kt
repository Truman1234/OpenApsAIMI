package app.aaps.plugins.aps.openAPSBoost

/**
 * The Boost settings the shadow run uses.
 *
 * AIMI has no Boost settings screen yet, so the shadow run uses the default values of Boost 6.3.3
 * (`BooleanKey`, `DoubleKey`, `IntKey` and `UnitDoubleKey` entries named `ApsBoost...` in the Boost
 * repository). There is one planned change: [useTdd] is on, because the shadow must use Boost's own
 * TDD-based ISF, not the AIMI ISF. Boost's auto-config does not run. All BG values are in mg/dL.
 */
internal data class BoostSettings(
    // ISF
    val useTdd: Boolean = true,
    val adjustSensitivity: Boolean = false,
    val autosensWhenNoTdd: Boolean = true,
    val dynIsfVelocityPct: Double = 100.0,
    val dynIsfBgCapMgdl: Double = 210.0,
    val dynIsfNormalTargetMgdl: Double = 99.0,
    val dynIsfAdjustmentFactorPct: Int = 100,
    val highTtRaisesSens: Boolean = false,
    val lowTtLowersSens: Boolean = false,
    // Boost SMB
    val boostBolusU: Double = 2.5,
    val boostMaxIobU: Double = 12.0,
    val boostInsulinReqPct: Double = 50.0,
    val boostScale: Double = 1.0,
    val enablePercentScale: Boolean = true,
    val percentScaleFactor: Double = 200.0,
    val enableCircadianIsf: Boolean = false,
    val allowWithHighTt: Boolean = false,
    val cumulativeSmbCap60MinU: Double = 10.0,
    val postRescueTightRampTrial: Boolean = false,
    // Night and sleep. The night window is a clock fact: Boost's tiers stay off inside it.
    val nightStartMin: Int = 22 * 60,
    val nightEndMin: Int = 7 * 60,
    val nightModeEnabled: Boolean = false,
    val nightModeDisableWithCob: Boolean = false,
    val nightModeDisableWithLowTt: Boolean = false,
    val nightModeAutoBySleep: Boolean = false,
    val nightModeBgOffsetMgdl: Double = 27.0,
    val sleepInHours: Double = 2.0,
    val sleepInSteps: Int = 250,
    val preSleepLeadMin: Int = 60,
    val sleepHysteresisMin: Int = 10,
    val wakeHrHysteresisMin: Int = 5,
    // Activity
    val inactivitySteps: Int = 500,
    val activitySteps5: Int = 420,
    val activitySteps15: Int = 800,
    val activitySteps30: Int = 1200,
    val activitySteps60: Int = 1800,
    val inactivityPct: Double = 130.0,
    val activityPct: Double = 80.0,
    val hrIntegrationEnabled: Boolean = false,
    val hrStressDetection: Boolean = false,
    val hrMaxBpm: Int = 180,
    val hrRestingBpm: Int = 60,
    val hrWindowMinutes: Int = 15,
    // The post-exercise recovery writes a temp target. The shadow never writes one, so it stays off.
    val postExerciseRecoveryEnabled: Boolean = false,
    // V6 (meal state machine)
    val v6Aggression: Double = 1.0,
    val v6ConfirmedCapU: Double = 2.5,
    val v6CommittedCapU: Double = 0.5,
    val v6FastCarbConfirm: Boolean = true,
    val v6ConfirmTranche: Boolean = false,
    val v6TrancheFraction: Double = 0.5,
    val v6TrancheThreshold: Double = 0.48,
    val v6AggressiveEarlyConfirm: Boolean = false,
    val v6ComposedFloorActive: Boolean = false,
    val v6VelocityBudgetActive: Boolean = false,
    val v6PrimerCapU: Double = 0.0,
    val v6HypoCaution: Double = 1.0,
    val v6Sensitivity: Double = 1.0,
    val v6PreMealTarget: Boolean = false,
)
