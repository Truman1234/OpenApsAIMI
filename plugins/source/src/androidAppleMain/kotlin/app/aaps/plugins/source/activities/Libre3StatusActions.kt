package app.aaps.plugins.source.activities

import app.aaps.plugins.libre3.Libre3CgmDriver
import app.aaps.plugins.libre3.identity.Libre3SensorStore
import app.aaps.plugins.source.Libre3Ingest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

// The parts of the Libre 3 status screen that are not drawing: the pre-soak action runner, the
// Connect / Disconnect button and "Forget this sensor". Shared by the Android status Activity and the
// iPhone status screen.

/**
 * Runs the pre-soak actions of the status screen and keeps the message the last one ended with.
 *
 * Promoting swaps the sensor that feeds the loop. A scope taken with `rememberCoroutineScope` is
 * cancelled the moment the composition goes away, so turning the phone while a promotion ran would
 * cut the swap in half and leave the user with no answer at all — on the one action that changes
 * where their insulin decisions come from. The work therefore runs here, outside the screen, and
 * the message is kept here too so a rebuilt screen shows it again.
 *
 * Process wide on purpose: anything owned by the activity dies with the activity, which is exactly
 * the problem. `Libre3StatusActivity.onCreate` empties it when the screen is opened fresh, and so
 * does the iPhone status screen.
 *
 * Shared code, in this package so the Android tests that use it keep their import.
 *
 * A throw leaves the message untouched.
 */
internal object Libre3PresoakAction {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val state = MutableStateFlow<String?>(null)

    /** What the last finished action left to say, or null when there is nothing. */
    val message: StateFlow<String?> = state.asStateFlow()

    /** Forgets the last message. */
    fun clear() {
        state.value = null
    }

    /**
     * Runs one pre-soak action and publishes the message it returns.
     *
     * @param work does the work and returns the sentence to show. A throw leaves the message
     *   untouched instead of reaching the default handler: this scope outlives every screen, so an
     *   escaping error here would take the whole app down, and a pre-soak must never do that.
     */
    fun run(work: suspend () -> String) {
        scope.launch {
            runCatching { work() }.getOrNull()?.let { state.value = it }
        }
    }
}

/** What a tap on the Connect / Disconnect button of the status screen did. */
internal enum class Libre3SessionButtonAction { DISCONNECTED, CONNECT_ASKED, REFUSED_PLUGIN_STOPPED }

/**
 * The Connect / Disconnect button of the status screen.
 *
 * The driver is asked for at the tap, never kept: after a promotion or a plugin restart the
 * instance from the first composition is retired, and a disconnect sent to it would leave the
 * real session running.
 */
internal fun libre3SessionButtonClick(
    sessionUp: Boolean,
    pluginStopped: Boolean,
    currentDriver: () -> Libre3CgmDriver,
    connect: () -> Unit,
): Libre3SessionButtonAction = when {
    sessionUp     -> {
        currentDriver().disconnect()
        Libre3SessionButtonAction.DISCONNECTED
    }

    pluginStopped -> Libre3SessionButtonAction.REFUSED_PLUGIN_STOPPED

    else          -> {
        connect()
        Libre3SessionButtonAction.CONNECT_ASKED
    }
}

/** Forgets the production sensor: the link is closed, the slot file emptied and the ingest marks reset. */
internal fun forgetSensor(driver: Libre3CgmDriver, store: Libre3SensorStore) {
    driver.disconnect()
    store.clear()
    Libre3Ingest.reset()
}
