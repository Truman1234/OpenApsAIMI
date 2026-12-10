package app.aaps.plugins.sync.garmin

import app.aaps.core.data.model.TE

/**
 * Which AIMI therapy mode the watch shows as `mode` in `/sgv.json` (`FCL`, `DINNER`, `COFFEE`, ...).
 *
 * Source: `origin/dev_OAPSAIMI` `LoopHubImpl.detectActiveTherapyMode` (`82370cdaae`, `e903113af8`,
 * `60010166bb`). It follows the keyword windows of the AIMI `Therapy` class in `:plugins:aps`, but
 * as a copy, so `:plugins:sync` does not depend on `:plugins:aps`. Keep the two in step.
 *
 * Pure: no clock, no database. The caller reads the NOTE events and passes the time.
 */
internal object GarminActiveTherapyMode {

    /** Same floor as `Therapy.FCL_MIN_WINDOW_MS`: FCL notes often have duration 0. */
    const val FCL_MIN_WINDOW_MS: Long = 60 * 60_000L

    /** `CoffeeRiseMode.DEFAULT_WINDOW_MIN`: window of a coffee note without a duration. */
    const val COFFEE_DEFAULT_WINDOW_MS: Long = 90 * 60_000L

    /** `CoffeeRiseMode.MAX_WINDOW_MIN`: a coffee note never lasts longer than this. */
    const val COFFEE_MAX_WINDOW_MS: Long = 150 * 60_000L

    /**
     * The active mode and when it ends.
     *
     * @param label the short label, for example `SPORT`.
     * @param endsAtMs when the mode ends: the latest end of the notes that keep this mode active.
     */
    data class ActiveMode(val label: String, val endsAtMs: Long)

    /**
     * Returns the short label of the active mode, or null when no mode is active.
     * The first match in priority order wins.
     */
    fun detect(allEvents: List<TE>, now: Long): String? = detectWithEnd(allEvents, now)?.label

    /** Like [detect], and also says when the mode ends. */
    fun detectWithEnd(allEvents: List<TE>, now: Long): ActiveMode? {
        // Context intents ("AIMI_CONTEXT:<id>:{json}") are not modes the person set, see Therapy.
        val events = allEvents.filterNot { it.isAimiContextNote() }

        // The latest end of the notes that match and are still running, or null when none runs.
        fun activeEnd(matches: (String) -> Boolean, endOf: (TE) -> Long): Long? =
            events.mapNotNull { event ->
                val note = event.note ?: return@mapNotNull null
                if (!matches(note)) return@mapNotNull null
                endOf(event).takeIf { now <= it }
            }.maxOrNull()

        fun keyword(keyword: String, minWindowMs: Long = 0L): Long? =
            activeEnd({ it.contains(keyword, ignoreCase = true) }) { it.timestamp + maxOf(it.duration, minWindowMs) }

        // High carb: also accept "high carb" with a space.
        fun highCarb(): Long? =
            activeEnd({ it.contains("highcarb", ignoreCase = true) || it.contains("high carb", ignoreCase = true) }) {
                it.timestamp + it.duration
            }

        fun bfast(): Long? =
            activeEnd({ it.contains("bfast", ignoreCase = true) || it.contains("breakfast", ignoreCase = true) }) {
                it.timestamp + it.duration
            }

        // Same keywords as CoffeeRiseMode (coffee / cafe / café). 90 min when the NOTE has no
        // duration, never more than 150 min (CoffeeRiseMode.windowMin).
        fun coffee(): Long? =
            activeEnd({
                it.contains("coffee", ignoreCase = true) || it.contains("cafe", ignoreCase = true) ||
                    it.contains("café", ignoreCase = true)
            }) { event ->
                val windowMs = if (event.duration <= 0L) COFFEE_DEFAULT_WINDOW_MS else minOf(event.duration, COFFEE_MAX_WINDOW_MS)
                event.timestamp + windowMs
            }

        // In priority order. After every meal mode: in the loop a declared meal switches the
        // coffee mode off (CoffeeRiseMode), so the watch must show the meal, not COFFEE.
        val rules: List<Pair<String, () -> Long?>> = listOf(
            "SPORT" to { keyword("sport") },
            "FCL" to { keyword("fcl", FCL_MIN_WINDOW_MS) },
            "DINNER" to { keyword("dinner") },
            "LUNCH" to { keyword("lunch") },
            "BFAST" to { bfast() },
            "HIGHCARB" to { highCarb() },
            "MEAL" to { keyword("meal") },
            "FASTING" to { keyword("fasting") },
            "LOWCARB" to { keyword("lowcarb") },
            "ANTICIP" to { keyword("anticip") },
            "COFFEE" to { coffee() },
        )
        for ((label, end) in rules) {
            end()?.let { return ActiveMode(label, it) }
        }
        return null
    }
}
