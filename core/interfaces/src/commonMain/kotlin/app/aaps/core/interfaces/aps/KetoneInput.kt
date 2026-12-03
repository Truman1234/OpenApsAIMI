package app.aaps.core.interfaces.aps

/**
 * A blood ketone value entered somewhere else than the AIMI settings, today from the watch.
 *
 * It ends up where a value typed into the AIMI settings ends up: the DKA guard uses it for 4 hours.
 * Values outside 0 to 8 mmol/L (0 to 83 mg/dL) are refused, the same limit as the settings field.
 * Implemented by the AIMI plugin (`AimiKetoneInput`), which `core:interfaces` must not depend on.
 *
 * Every value carries its own unit ([mgdl]), so a change of the unit setting between the check and the
 * confirmation cannot change what is stored.
 */
interface KetoneInput {

    /** True when the user has chosen mg/dL as ketone unit in the AIMI settings, false for mmol/L. */
    val unitMgdl: Boolean

    /**
     * The value as a readable confirmation line, for example "Ketones: 8 mg/dL (0.8 mmol/L)", or
     * null when it is not a valid entry.
     *
     * @param value in mg/dL when [mgdl] is true, else in mmol/L.
     */
    fun confirmationText(value: Double, mgdl: Boolean): String?

    /**
     * Stores the value for the DKA guard, measured at [nowMs]. False, and nothing stored, when it is
     * not a valid entry.
     *
     * @param value in mg/dL when [mgdl] is true, else in mmol/L.
     */
    fun store(value: Double, mgdl: Boolean, nowMs: Long): Boolean

    /**
     * The ketone value the DKA guard uses at [nowMs], from the watch or the settings field, or null
     * when there is none or it is older than the 4 hours it counts.
     */
    fun lastValue(nowMs: Long): KetoneReading?
}

/**
 * A stored ketone value.
 *
 * @param text the value in the user's unit, ready to show, for example "3 mg/dL"
 * @param timestampMs when it was measured (entered)
 * @param validUntilMs when the DKA guard stops using it
 */
data class KetoneReading(val text: String, val timestampMs: Long, val validUntilMs: Long)
