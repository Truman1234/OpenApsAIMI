package app.aaps.plugins.sync.garmin

import app.aaps.core.data.model.RM

/**
 * Garmin `/loop` decision: which running mode the watch may ask for, and for how long.
 *
 * The watch sends the `RM.Mode` name it got in `loopNext` of `/sgv.json?aimi=true`. Only the modes a
 * user can pick on the phone are accepted. A pump disconnect stays on `/connect`. A user suspend needs
 * a duration; the loop modes have none. Whether the change is allowed right now is checked later by
 * the shared executor, not here.
 *
 * Pure: no clock, no preferences, no platform code.
 */
internal object GarminLoopMode {

    /** Longest user suspend from the watch, in minutes. The phone offers at most 10 h too. */
    const val SUSPEND_MAX_MIN: Int = 600

    /** Suspend length when the watch sent none or a wrong one. */
    const val SUSPEND_DEFAULT_MIN: Int = 60

    val allowedModes: Set<RM.Mode> = setOf(
        RM.Mode.CLOSED_LOOP,
        RM.Mode.CLOSED_LOOP_LGS,
        RM.Mode.OPEN_LOOP,
        RM.Mode.DISABLED_LOOP,
        RM.Mode.SUSPENDED_BY_USER,
        RM.Mode.RESUME,
    )

    data class Decision(val mode: RM.Mode, val durationMinutes: Int)

    /** The accepted mode and duration, or null when [rawMode] is not a mode the watch may ask for. */
    fun decide(rawMode: String?, rawDuration: String?): Decision? {
        val name = rawMode?.trim()?.uppercase() ?: return null
        val mode = allowedModes.firstOrNull { it.name == name } ?: return null
        if (mode != RM.Mode.SUSPENDED_BY_USER) return Decision(mode, 0)
        val minutes = rawDuration?.trim()?.toIntOrNull()?.takeIf { it in 1..SUSPEND_MAX_MIN } ?: SUSPEND_DEFAULT_MIN
        return Decision(mode, minutes)
    }

    /** The answer for the watch: `{"ok":true,"mode":"OPEN_LOOP"}` or `{"ok":false,"error":"key"}`. */
    fun json(ok: Boolean, error: String?, mode: String? = null): String = buildString {
        append("{\"ok\":").append(ok)
        if (mode != null) append(",\"mode\":\"").append(mode).append('"')
        if (error != null) append(",\"error\":\"").append(error).append('"')
        append('}')
    }
}
