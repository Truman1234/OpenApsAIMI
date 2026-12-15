package app.aaps.plugins.aps.openAPSBoostV5

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.floor

/**
 * Keeps the V6 meal state machine state between loop cycles, as one JSON text.
 *
 * Ported from Boost 6.3.3 `V5StateStore`. Boost stores the text in its own preference key. Here the
 * caller passes [loadRaw] and [saveRaw], so the shadow run can keep its state where it wants, and
 * the store has no link to the Boost keys. The JSON fields and their fallbacks are unchanged.
 */
class V5StateStore(
    private val loadRaw: () -> String,
    private val saveRaw: (String) -> Unit,
    private val aapsLogger: AAPSLogger? = null,
) {

    /** Last state, kept in memory. Null before the first load. */
    @Volatile private var cached: V5PersistedState? = null

    fun load(): V5PersistedState {
        cached?.let { return it }
        val raw = loadRaw()
        if (raw.isBlank()) {
            val fresh = V5PersistedState()
            cached = fresh
            return fresh
        }
        val loaded = try {
            val json = Json.parseToJsonElement(raw).jsonObject
            val state = MealHypothesisState(
                state = MealHypothesis.valueOf(json.getValue("mealHypothesis").jsonPrimitive.content),
                ageCycles = json.getValue("mealHypothesisAge").jsonPrimitive.int,
                lastAgeMs = json.optLong("mealHypothesisLastAgeMs", 0L),
                maxScoreInObserving = json.optDouble("maxScoreInObserving", 0.0),
                maxEventualBgOffsetInObserving = json.optDouble("maxEventualBgOffsetInObserving", 0.0),
                committedInSession = json.optBoolean("committedInSession", false),
                lastCommitMs = json.optLong("lastCommitMs", 0L),
                nonPositiveRunStartMs = json.optLong("nonPositiveRunStartMs", 0L),
                maxScoreAtMs = json.optLong("maxScoreAtMs", 0L),
                maxOffsetAtMs = json.optLong("maxOffsetAtMs", 0L),
            )
            V5PersistedState(
                mealHypothesis = state,
                mlMealLikelyNullStreak = json.optInt("mlMealLikelyNullStreak", 0),
                primerAppliedU = json.optDouble("primerAppliedU", 0.0),
                primerNettingResidualU = json.optDouble("primerNettingResidualU", 0.0),
                primerIobU = json.optDouble("primerIobU", 0.0),
                primerIobUpdatedMs = json.optLong("primerIobUpdatedMs", 0L),
            )
        } catch (e: Exception) {
            // Broken state: start again from IDLE and clear the text.
            aapsLogger?.error(LTag.APS, "V5StateStore: corrupt persisted state, resetting to IDLE (${e.message})")
            saveRaw("")
            V5PersistedState()
        }
        cached = loaded
        return loaded
    }

    fun save(state: V5PersistedState) {
        cached = state
        // lastCycleScore is not saved on purpose: it lives only in memory, as in Boost.
        val json = buildJsonObject {
            put("mealHypothesis", state.mealHypothesis.state.name)
            put("mealHypothesisAge", state.mealHypothesis.ageCycles)
            put("mealHypothesisLastAgeMs", state.mealHypothesis.lastAgeMs)
            put("maxScoreInObserving", state.mealHypothesis.maxScoreInObserving)
            put("maxEventualBgOffsetInObserving", state.mealHypothesis.maxEventualBgOffsetInObserving)
            put("committedInSession", state.mealHypothesis.committedInSession)
            put("lastCommitMs", state.mealHypothesis.lastCommitMs)
            put("nonPositiveRunStartMs", state.mealHypothesis.nonPositiveRunStartMs)
            put("maxScoreAtMs", state.mealHypothesis.maxScoreAtMs)
            put("maxOffsetAtMs", state.mealHypothesis.maxOffsetAtMs)
            put("mlMealLikelyNullStreak", state.mlMealLikelyNullStreak)
            put("primerAppliedU", state.primerAppliedU)
            put("primerNettingResidualU", state.primerNettingResidualU)
            put("primerIobU", state.primerIobU)
            put("primerIobUpdatedMs", state.primerIobUpdatedMs)
        }
        saveRaw(json.toString())
    }

    /** Back to IDLE. */
    fun clear() {
        cached = null
        saveRaw("")
    }

    private companion object {

        // Same fallbacks as org.json opt*: a missing key, a JSON null or a wrong type gives the fallback.
        fun JsonObject.prim(key: String): JsonPrimitive? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }
        fun JsonObject.optLong(key: String, fallback: Long): Long = prim(key)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() } ?: fallback
        fun JsonObject.optInt(key: String, fallback: Int): Int = prim(key)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() } ?: fallback
        fun JsonObject.optDouble(key: String, fallback: Double): Double = prim(key)?.doubleOrNull ?: fallback
        fun JsonObject.optBoolean(key: String, fallback: Boolean): Boolean = prim(key)?.booleanOrNull ?: fallback
    }
}

/** The single formatter for the short gate-reduction summary. */
fun formatGateReduction(r: GateReductions): String = listOfNotNull(
    r.iobHeadroomBrake.takeIf { it < 1.0 }?.let { "iobHeadroom:${formatScale(it)}" },
    r.postActionRiskCheck.takeIf { it < 1.0 }?.let { "postAction:${formatScale(it)}" },
    r.decelerationBrake.takeIf { it < 1.0 }?.let { "decel:${formatScale(it)}" },
    r.sensorQualityCheck.takeIf { it < 1.0 }?.let { "sensor:${formatScale(it)}" },
    r.hardGateFired?.let { "HARD:$it" },
    if (r.maxIobClampApplied) "maxIOB" else null,
    if (r.dynamicSpikeCapped) "spike" else null,
).joinToString(",").ifEmpty { "none" }

/**
 * Two decimals with a dot, for every locale (Boost used `String.format(Locale.US, "%.2f")`).
 * Rounds half away from zero; the gate scales are between 0 and 1.
 */
private fun formatScale(v: Double): String {
    val hundredths = floor(abs(v) * 100.0 + 0.5).toLong()
    val sign = if (v < 0 && hundredths != 0L) "-" else ""
    val whole = hundredths / 100
    val frac = (hundredths % 100).toString().padStart(2, '0')
    return "$sign$whole.$frac"
}
