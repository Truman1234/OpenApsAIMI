package app.aaps.plugins.source

/**
 * Decides what to do when the G6 driver thread is past its own deadline.
 *
 * Every wait in the G6 driver and radio has a timeout, so a driver past its deadline is stuck.
 * On 2026-12-18 an iPhone stayed in "Pairing" for 20 minutes after a link stopped in the middle,
 * and only a restart of the app helped. The plugin asks this class once a minute.
 *
 * A stuck driver is stopped and started again: stopping disconnects the link, which ends the
 * wait it hangs in. When that does not help [MAX_QUIET_RESTARTS] times in a row, the person is
 * told as well, because then only a restart of the app is left.
 */
class DexcomG6Watchdog {

    enum class Action {
        /** The driver is on time. */
        NONE,

        /** Stop the driver and start it again. */
        RESTART,

        /** Restart, and tell the person to restart the app if it stays stuck. */
        RESTART_AND_ALERT,
    }

    private var restartsInARow = 0

    /** [stalledSinceMs] is the driver's own answer: null while it is on time. */
    fun check(stalledSinceMs: Long?): Action {
        if (stalledSinceMs == null) {
            restartsInARow = 0
            return Action.NONE
        }
        restartsInARow += 1
        return if (restartsInARow > MAX_QUIET_RESTARTS) Action.RESTART_AND_ALERT else Action.RESTART
    }

    fun reset() {
        restartsInARow = 0
    }

    companion object {
        /** How often the plugin asks. */
        const val CHECK_PERIOD_MS: Long = 60_000L

        /** Restarts in a row without telling the person. */
        const val MAX_QUIET_RESTARTS: Int = 2
    }
}
