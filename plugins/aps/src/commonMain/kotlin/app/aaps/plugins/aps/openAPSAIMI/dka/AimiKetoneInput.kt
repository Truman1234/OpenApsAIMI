package app.aaps.plugins.aps.openAPSAIMI.dka

import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.aps.KetoneInput
import app.aaps.core.interfaces.aps.KetoneReading
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.utils.DecimalFormatter
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.plugins.aps.ApsStrings
import app.aaps.plugins.aps.openAPSAIMI.aimiFmt0
import app.aaps.plugins.aps.openAPSAIMI.aimiFmt1
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/** 8 mmol/L, about 83 mg/dL. Higher values are typing errors. The limit of every ketone entry. */
internal const val MAX_KETONE_MMOL = 8.0

internal fun isValidKetoneMmol(mmol: Double): Boolean = mmol.isFinite() && mmol >= 0.0 && mmol <= MAX_KETONE_MMOL

/**
 * Stores a ketone value for the DKA guard, the same for the settings field and the watch: the value,
 * its time, and a reset of the last risk, so the next loop run alerts for the new value.
 */
internal fun storeKetoneMmol(preferences: Preferences, mmol: Double, nowMs: Long) {
    preferences.put(AimiDkaDoubleStateKey.KetoneMmol, mmol)
    preferences.put(AimiDkaLongStateKey.KetoneTimestamp, nowMs)
    preferences.put(AimiDkaIntStateKey.LastRisk, 0)
}

/** How long the DKA guard uses a ketone value. */
internal val KETONE_VALIDITY_MS: Long = DkaConfig().ketoneValidityMs

/**
 * The stored ketone value in mmol/L and its time, or null when there is none or it no longer counts
 * at [nowMs]. The same rule as the DKA guard.
 */
internal fun lastKetone(mmol: Double, timestampMs: Long, nowMs: Long): Pair<Double, Long>? =
    if (timestampMs > 0L && nowMs - timestampMs <= KETONE_VALIDITY_MS && isValidKetoneMmol(mmol)) mmol to timestampMs else null

/** The ketone value in the user's unit, ready to show: "3 mg/dL" or "0.3 mmol/L". */
internal fun ketoneText(rh: TextResolver, mmol: Double, mgdl: Boolean): String =
    if (mgdl) rh.gs(ApsStrings.aimi_dka_ketone_value_mgdl_only, aimiFmt0(KetoneUnit.MGDL.fromMmol(mmol)))
    else rh.gs(ApsStrings.aimi_dka_ketone_value_mmol, aimiFmt1(mmol))

/** [KetoneInput] for the AIMI DKA guard. Used by the watch (`DataHandlerMobile`). */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class AimiKetoneInput(
    private val preferences: Preferences,
    private val rh: TextResolver,
    private val decimalFormatter: DecimalFormatter,
    private val aapsLogger: AAPSLogger,
) : KetoneInput {

    override val unitMgdl: Boolean
        get() = preferences.get(AimiDkaStringKey.KetoneUnitChoice) == KetoneUnit.MGDL.name

    override fun confirmationText(value: Double, mgdl: Boolean): String? {
        val mmol = toMmol(value, mgdl) ?: return null
        val shown = if (mgdl) rh.gs(ApsStrings.aimi_dka_ketone_value_mgdl, decimalFormatter.to0Decimal(value), decimalFormatter.to1Decimal(mmol))
        else rh.gs(ApsStrings.aimi_dka_ketone_value_mmol, decimalFormatter.to1Decimal(mmol))
        return rh.gs(InterfacesStrings.confirmation_line, rh.gs(ApsStrings.aimi_dka_ketones), shown)
    }

    override fun store(value: Double, mgdl: Boolean, nowMs: Long): Boolean {
        val mmol = toMmol(value, mgdl) ?: return false
        storeKetoneMmol(preferences, mmol, nowMs)
        aapsLogger.info(LTag.APS, "AIMI DKA: ketone value from the watch stored")
        return true
    }

    override fun lastValue(nowMs: Long): KetoneReading? {
        val (mmol, at) = lastKetone(
            preferences.get(AimiDkaDoubleStateKey.KetoneMmol),
            preferences.get(AimiDkaLongStateKey.KetoneTimestamp),
            nowMs
        ) ?: return null
        return KetoneReading(ketoneText(rh, mmol, unitMgdl), at, at + KETONE_VALIDITY_MS)
    }

    private fun toMmol(value: Double, mgdl: Boolean): Double? =
        (if (mgdl) KetoneUnit.MGDL.toMmol(value) else value).takeIf { isValidKetoneMmol(it) }
}
