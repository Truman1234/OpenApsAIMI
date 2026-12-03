package app.aaps.plugins.aps.openAPSAIMI.dka

import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.aps.KetoneInput
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.utils.DecimalFormatter
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.plugins.aps.ApsStrings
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

    private fun toMmol(value: Double, mgdl: Boolean): Double? =
        (if (mgdl) KetoneUnit.MGDL.toMmol(value) else value).takeIf { isValidKetoneMmol(it) }
}
