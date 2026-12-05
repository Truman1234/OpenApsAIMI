package app.aaps.plugins.sync.liveactivity

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What the user chose to see. Read from the settings at each send. */
data class LiveActivitySettings(
    val enabled: Boolean,
    val showChart: Boolean,
    val showIobCob: Boolean,
    val showLoop: Boolean,
    /** Today's time in range (3.9 to 10 mmol/L), from midnight. */
    val showTir: Boolean = false,
    /** Today's total insulin. */
    val showTdd: Boolean = false,
    /** The eventual glucose of the last loop run. */
    val showEventual: Boolean = false,
    /** The DKA risk of the AIMI guard, only while it is raised. */
    val showDka: Boolean = false,
)

/**
 * The text sent to Swift: the widget state (`WidgetStateJson` in `:ui`) plus three flags,
 * `showChart`, `showIobCob` and `showLoop`, and `extras`, the [LiveActivityExtra] list the user
 * switched on (left out when empty), and `chartLowMgdl`/`chartHighMgdl`, the range the chart points
 * are coloured against (the TIR range). The Swift struct `AapsActivityAttributes.ContentState` decodes
 * all of it; `extras` is optional there, so the home widgets, which never send it, still decode.
 */
object LiveActivityPayload {

    fun encode(state: JsonObject, settings: LiveActivitySettings, extras: List<LiveActivityExtra> = emptyList()): String =
        JsonObject(
            state + buildMap {
                put("showChart", JsonPrimitive(settings.showChart))
                put("showIobCob", JsonPrimitive(settings.showIobCob))
                put("showLoop", JsonPrimitive(settings.showLoop))
                if (extras.isNotEmpty()) put("extras", LiveActivityExtra.toJson(extras))
                put("chartLowMgdl", JsonPrimitive(LiveActivityExtrasRules.TIR_LOW_MGDL))
                put("chartHighMgdl", JsonPrimitive(LiveActivityExtrasRules.TIR_HIGH_MGDL))
            }
        ).toString()
}
