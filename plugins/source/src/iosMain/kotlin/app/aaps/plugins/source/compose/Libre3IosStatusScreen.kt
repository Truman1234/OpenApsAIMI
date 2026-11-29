package app.aaps.plugins.source.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.aaps.plugins.libre3.identity.Libre3SensorStore
import app.aaps.plugins.source.Libre3NativePlugin
import app.aaps.plugins.source.activities.Libre3PresoakAction

/**
 * The Libre 3 status screen on iPhone: the shared [Libre3StatusContent] with the iPhone frame.
 *
 * Android opens the Start screen as its own Activity. Here "Scan a sensor" opens it in place, and
 * its back arrow returns to the status, so the person never has to find the Start entry in the
 * settings again after a pre-soak or a forgotten sensor.
 *
 * iPhone has no driver log screen yet, so the log buttons are left out.
 *
 * @param startScreen the Start screen, given its own back action.
 */
@Composable
internal fun Libre3IosStatusScreen(
    plugin: Libre3NativePlugin,
    store: Libre3SensorStore,
    startScreen: @Composable (onBack: () -> Unit) -> Unit,
    formatGlucose: (Double) -> String,
    formatTime: (Long) -> String,
    formatAge: (Long) -> String,
    promotionThrewText: () -> String,
    onBack: () -> Unit,
) {
    var showStart by rememberSaveable { mutableStateOf(false) }

    // Only on a fresh visit, as `Libre3StatusActivity.onCreate` does: an answer from an hour ago must
    // not greet the person when the screen is opened again.
    LaunchedEffect(Unit) { Libre3PresoakAction.clear() }

    if (showStart) {
        startScreen { showStart = false }
        return
    }
    Libre3StatusContent(
        onBack = onBack,
        onOpenLog = null,
        onOpenStart = { showStart = true },
        onConnect = { address -> plugin.connectStoredSensor(address) },
        isPluginStopped = { plugin.isStopped() },
        stagingStateFlow = plugin.stagingState,
        stagingEvidenceFlow = plugin.stagingEvidence,
        stagingLifecycleFlow = plugin.stagingLifecycle,
        stagingCurveFlow = plugin.stagingCurve,
        formatGlucose = formatGlucose,
        formatTime = formatTime,
        formatAge = formatAge,
        // A pre-soak failure must never take production with it, so every staging call from this
        // screen is wrapped, as on Android.
        onPromote = { plugin.promoteStagingToProduction(allowEarly = true) },
        onCancelStaging = { runCatching { plugin.cancelStaging() } },
        onSensorForgotten = { plugin.refreshSessionService() },
        presoakMessageFlow = Libre3PresoakAction.message,
        runPresoakAction = { work -> Libre3PresoakAction.run(work) },
        store = store,
        promotionThrewText = promotionThrewText,
    )
}
