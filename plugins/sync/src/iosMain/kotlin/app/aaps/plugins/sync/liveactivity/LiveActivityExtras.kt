package app.aaps.plugins.sync.liveactivity

import app.aaps.core.data.configuration.Constants
import app.aaps.core.data.model.TDD
import app.aaps.core.data.time.SystemTimeZone
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.aps.DkaStatus
import app.aaps.core.interfaces.aps.DkaStatusSnapshot
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.pump.VirtualPump
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.stats.TddCalculator
import app.aaps.core.interfaces.utils.MidnightTime
import app.aaps.plugins.sync.SyncStrings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

/**
 * One more value on the Live Activity, below the glucose: today's time in range, today's insulin,
 * the eventual glucose of the last loop run or the DKA risk of the AIMI guard.
 *
 * [label] and [text] are finished and translated. [level] lets Swift colour the value: for [Kind.DKA]
 * the risk name (`WATCH`, `WARNING`, `CRITICAL`), for [Kind.TIR] the grade ([LiveActivityExtrasRules.tirGrade]),
 * for [Kind.EVENTUAL] the range against the TIR range (`LOW`, `IN_RANGE`, `HIGH`). Null for TDD.
 *
 * Swift shows these only while the reading is fresh. They were built at the same time as the
 * reading, so an old reading means old values; an old eventual glucose or DKA risk must never look
 * current.
 */
data class LiveActivityExtra(val kind: Kind, val label: String, val text: String, val level: String? = null) {

    enum class Kind { TIR, TDD, EVENTUAL, DKA }

    fun toJson(): JsonObject = JsonObject(
        buildMap {
            put("kind", JsonPrimitive(kind.name))
            put("label", JsonPrimitive(label))
            put("text", JsonPrimitive(text))
            if (level != null) put("level", JsonPrimitive(level))
        }
    )

    companion object {

        fun toJson(extras: List<LiveActivityExtra>): JsonArray = JsonArray(extras.map { it.toJson() })
    }
}

/**
 * The rules behind [LiveActivityExtra], as plain functions so they can be tested without the app.
 */
object LiveActivityExtrasRules {

    /** Readings under this are sensor errors, as in `TirCalculatorImpl` and the statistics screen. */
    const val MIN_VALID_MGDL = 39.0

    /** The range of the statistics screen and the watch statistics page: 3.9 to 10 mmol/L. */
    const val TIR_LOW_MGDL = Constants.STATS_RANGE_LOW_MMOL * Constants.MMOLL_TO_MGDL
    const val TIR_HIGH_MGDL = Constants.STATS_RANGE_HIGH_MMOL * Constants.MMOLL_TO_MGDL

    /** A loop result older than this is not shown: the same three loop runs as `DkaStatus`. */
    const val MAX_LOOP_AGE_MS = DkaStatus.DEFAULT_MAX_AGE_MS

    /**
     * Share of the valid readings in [low]..[high] (both included, as `TirCalculatorImpl`), in whole
     * percent. Null when there is no valid reading, so nothing is shown rather than "0 %".
     */
    fun tirPercent(valuesMgdl: List<Double>, low: Double = TIR_LOW_MGDL, high: Double = TIR_HIGH_MGDL): Int? {
        val valid = valuesMgdl.filter { it.isFinite() && it >= MIN_VALID_MGDL }
        if (valid.isEmpty()) return null
        return (valid.count { it in low..high } * 100.0 / valid.size).roundToInt()
    }

    /**
     * The grade Swift colours today's TIR with: `GOOD` from 70 % (the consensus target), `FAIR` from
     * 50 %, `POOR` below.
     */
    fun tirGrade(percent: Int): String = when {
        percent >= 70 -> "GOOD"
        percent >= 50 -> "FAIR"
        else          -> "POOR"
    }

    /** Where the eventual glucose lies against the TIR range: `LOW`, `IN_RANGE` or `HIGH`. */
    fun eventualRange(mgdl: Double, low: Double = TIR_LOW_MGDL, high: Double = TIR_HIGH_MGDL): String = when {
        mgdl < low  -> "LOW"
        mgdl > high -> "HIGH"
        else        -> "IN_RANGE"
    }

    /** Today's total insulin. A zero total means "not stored", as in the phone's TDD lists. Null for none. */
    fun tddTotal(tdd: TDD?): Double? {
        tdd ?: return null
        val total = if (tdd.totalAmount > 0) tdd.totalAmount else tdd.basalAmount + tdd.bolusAmount
        return total.takeIf { it.isFinite() && it >= 0.0 }
    }

    /**
     * The eventual glucose of the last loop run, or null when it must not be shown: no run, a run that
     * stopped early (it calculated nothing), a run older than [MAX_LOOP_AGE_MS], no real value, or a
     * loop that drives the virtual pump. A phone that only mirrors the real loop (a second phone with
     * the virtual pump) computes its own prediction from its own IOB; it is not the prediction of the
     * loop that gives the insulin and must not look like it.
     */
    fun eventualMgdl(value: Double?, lastRunMs: Long?, stoppedEarly: Boolean, now: Long, virtualPump: Boolean = false): Double? {
        if (value == null || lastRunMs == null || stoppedEarly || virtualPump) return null
        if (now - lastRunMs !in 0..MAX_LOOP_AGE_MS) return null
        return value.takeIf { it.isFinite() && it >= MIN_VALID_MGDL }
    }

    /** The risks that are shown even when the user switched the DKA value off: they need action. */
    val DKA_ALWAYS_SHOWN = setOf("WARNING", "CRITICAL")

    /**
     * The DKA risk is shown only while it is raised. `NONE` and "unknown" add nothing to the lock screen.
     * With the switch off ([switchedOn] false) only [DKA_ALWAYS_SHOWN] is shown: a quiet lock screen
     * must not hide a risk that needs action.
     */
    fun dkaShown(snapshot: DkaStatusSnapshot?, switchedOn: Boolean = true): DkaStatusSnapshot? =
        snapshot?.takeIf { it.isRaised && (switchedOn || it.risk in DKA_ALWAYS_SHOWN) }
}

/**
 * Builds the [LiveActivityExtra] list the user switched on, in a fixed order: TIR, TDD, eventual
 * glucose, DKA. The DKA risk goes first when it is raised, because it is the one that needs action.
 *
 * TIR uses the readings from midnight, with the range and the rules of the statistics screen (the
 * watch statistics page does the same). TDD comes from [TddCalculator.calculateToday]. Each part
 * that fails is left out and logged; the glucose itself never waits on these.
 */
class LiveActivityExtrasBuilder(
    private val persistenceLayer: PersistenceLayer,
    private val tddCalculator: TddCalculator,
    private val dkaStatus: DkaStatus,
    private val loop: Loop,
    private val activePlugin: ActivePlugin,
    private val profileUtil: ProfileUtil,
    private val rh: TextResolver,
    private val nowMs: () -> Long,
    private val log: (String) -> Unit,
) {

    suspend fun build(settings: LiveActivitySettings): List<LiveActivityExtra> {
        val now = nowMs()
        val out = mutableListOf<LiveActivityExtra>()
        // Always asked: from WARNING on the risk is shown even with the switch off.
        part("DKA") {
            LiveActivityExtrasRules.dkaShown(dkaStatus.current(now), settings.showDka)?.let {
                out.add(LiveActivityExtra(LiveActivityExtra.Kind.DKA, rh.gs(SyncStrings.live_activity_dka_label), dkaText(it.risk), it.risk))
            }
        }
        if (settings.showTir) part("TIR") {
            val midnight = MidnightTime.before(now, SystemTimeZone.current())
            val values = persistenceLayer.getBgReadingsDataFromTimeToTime(midnight, now, true).map { it.value }
            LiveActivityExtrasRules.tirPercent(values)?.let {
                out.add(LiveActivityExtra(LiveActivityExtra.Kind.TIR, rh.gs(SyncStrings.live_activity_tir_label), rh.gs(SyncStrings.live_activity_percent, it), LiveActivityExtrasRules.tirGrade(it)))
            }
        }
        if (settings.showTdd) part("TDD") {
            LiveActivityExtrasRules.tddTotal(tddCalculator.calculateToday())?.let {
                out.add(LiveActivityExtra(LiveActivityExtra.Kind.TDD, rh.gs(SyncStrings.live_activity_tdd_label), rh.gs(InterfacesStrings.format_insulin_units, it)))
            }
        }
        if (settings.showEventual) part("eventual") {
            val lastRun = loop.lastRun
            val request = lastRun?.request
            val value = request?.json()?.get("eventualBG")?.jsonPrimitive?.doubleOrNull
            val virtualPump = activePlugin.activePump.selectedActivePump() is VirtualPump
            LiveActivityExtrasRules.eventualMgdl(value, lastRun?.lastAPSRun, request?.stoppedEarly ?: false, now, virtualPump)?.let {
                out.add(
                    LiveActivityExtra(
                        LiveActivityExtra.Kind.EVENTUAL, rh.gs(SyncStrings.live_activity_eventual_label),
                        profileUtil.fromMgdlToStringInUnits(it), LiveActivityExtrasRules.eventualRange(it)
                    )
                )
            }
        }
        return out
    }

    private fun dkaText(risk: String): String = when (risk) {
        "WATCH"    -> rh.gs(SyncStrings.live_activity_dka_watch)
        "WARNING"  -> rh.gs(SyncStrings.live_activity_dka_warning)
        "CRITICAL" -> rh.gs(SyncStrings.live_activity_dka_critical)
        else       -> risk
    }

    private inline fun part(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Live Activity: $name left out: ${e.message}")
        }
    }
}
