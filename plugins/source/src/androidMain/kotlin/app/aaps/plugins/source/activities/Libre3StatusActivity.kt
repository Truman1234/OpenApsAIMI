package app.aaps.plugins.source.activities

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.resources.ResourceHelper
import app.aaps.core.interfaces.source.CgmSensorLifecycle
import app.aaps.core.interfaces.source.CgmStagingEvidence
import app.aaps.core.interfaces.source.PromotionRejectReason
import app.aaps.core.interfaces.source.PromotionResult
import app.aaps.core.interfaces.source.StagingState
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.ui.compose.AapsTheme
import app.aaps.core.ui.compose.LocalPreferences
import app.aaps.core.ui.compose.MetroAppCompatActivity
import app.aaps.plugins.libre3.Libre3CgmDriver
import app.aaps.plugins.libre3.Libre3CgmDrivers
import app.aaps.plugins.libre3.identity.Libre3SensorStore
import app.aaps.plugins.source.Libre3NativePlugin
import app.aaps.plugins.source.Libre3PresoakPoint
import app.aaps.plugins.source.R
import app.aaps.plugins.source.compose.Libre3StatusContent
import app.aaps.plugins.source.compose.formatSensorAge
import app.aaps.plugins.source.logs.DriverLogFilter
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Shows which sensor is stored and what the session is doing. The screen itself is shared code, see
 * [Libre3StatusContent].
 *
 * It is also the detail view of a pre-soak: the pre-soak warm-up notification opens this screen.
 */
class Libre3StatusActivity : MetroAppCompatActivity() {

    @Inject lateinit var preferences: Preferences

    @Inject lateinit var plugin: Libre3NativePlugin

    @Inject lateinit var profileUtil: ProfileUtil

    @Inject lateinit var dateUtil: DateUtil

    @Inject lateinit var rh: ResourceHelper

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Other apps may not draw over this screen: an overlay could hide what a tap really does, here on a
        // sensor (start, calibration, pre-soak). Same as ComposeMainActivity. Needs HIDE_OVERLAY_WINDOWS.
        window.setHideOverlayWindows(true)
        // Only on a fresh visit, never on a rebuild: the message has to survive a rotation, but an
        // answer from an hour ago must not greet the user when the screen is opened again.
        if (savedInstanceState == null) Libre3PresoakAction.clear()
        setContent {
            CompositionLocalProvider(LocalPreferences provides preferences) {
                AapsTheme {
                    Libre3StatusScreen(
                        onBack = { finish() },
                        onOpenLog = {
                            startActivity(
                                Intent(this, CgmDriverLogActivity::class.java)
                                    .putExtra(CgmDriverLogActivity.EXTRA_FILTER, DriverLogFilter.LIBRE3.name)
                            )
                        },
                        onOpenStart = {
                            startActivity(Intent(this, Libre3StartActivity::class.java))
                        },
                        onConnect = { address -> plugin.connectStoredSensor(address) },
                        isPluginStopped = { plugin.isStopped() },
                        stagingStateFlow = plugin.stagingState,
                        stagingEvidenceFlow = plugin.stagingEvidence,
                        stagingLifecycleFlow = plugin.stagingLifecycle,
                        stagingCurveFlow = plugin.stagingCurve,
                        formatGlucose = { mgdl -> profileUtil.fromMgdlToStringWithUnits(mgdl) },
                        formatTime = { epochMs -> dateUtil.timeString(epochMs) },
                        formatAge = { millis -> formatSensorAge(millis, rh) },
                        // A pre-soak failure must never take production with it, so every staging
                        // call from this screen is wrapped here.
                        onPromote = { plugin.promoteStagingToProduction(allowEarly = true) },
                        onCancelStaging = { runCatching { plugin.cancelStaging() } },
                        onSensorForgotten = { plugin.refreshSessionService() },
                        presoakMessageFlow = Libre3PresoakAction.message,
                        runPresoakAction = { work -> Libre3PresoakAction.run(work) },
                    )
                }
            }
        }
    }
}

/**
 * What the screen says when `onPromote` throws before any [PromotionResult].
 *
 * The identity is read from the production store after the throw. A failure of that read is its
 * own sentence: the screen does not invent a serial, and it does not keep the previous message.
 */
private fun promotionThrew(context: Context, store: Libre3SensorStore): String {
    val read = runCatching { store.loadIdentity()?.serialNumber }
    return read.fold(
        onSuccess = { serial ->
            context.getString(
                R.string.libre3_presoak_promote_threw,
                serial ?: context.getString(R.string.libre3_presoak_promote_threw_none),
            )
        },
        onFailure = { context.getString(R.string.libre3_presoak_promote_threw_unreadable) },
    )
}

/**
 * The Android frame of [Libre3StatusContent]: the production slot file and the texts of the
 * `Context` this screen runs in. The parameters are those of the shared screen.
 */
@Composable
internal fun Libre3StatusScreen(
    onBack: () -> Unit,
    onOpenLog: () -> Unit,
    onOpenStart: () -> Unit,
    onConnect: (String) -> Unit,
    /** True while the plugin is switched off: Connect and Promote are then refused with a message. */
    isPluginStopped: () -> Boolean,
    stagingStateFlow: StateFlow<StagingState>,
    stagingEvidenceFlow: StateFlow<CgmStagingEvidence?>,
    stagingLifecycleFlow: StateFlow<CgmSensorLifecycle?>,
    stagingCurveFlow: StateFlow<List<Libre3PresoakPoint>>,
    formatGlucose: (Double) -> String,
    formatTime: (Long) -> String,
    formatAge: (Long) -> String,
    onPromote: suspend () -> PromotionResult,
    onCancelStaging: () -> Unit,
    onSensorForgotten: () -> Unit,
    presoakMessageFlow: StateFlow<String?>,
    runPresoakAction: (suspend () -> String) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * The production driver, asked again at every use. A promotion or a plugin restart replaces
     * the instance, so one kept from the first composition would be a retired driver.
     */
    currentDriver: () -> Libre3CgmDriver = { Libre3CgmDrivers.default() },
) {
    val context = LocalContext.current
    val store = remember { Libre3SensorStore(context) }
    Libre3StatusContent(
        onBack = onBack,
        onOpenLog = onOpenLog,
        onOpenStart = onOpenStart,
        onConnect = onConnect,
        isPluginStopped = isPluginStopped,
        stagingStateFlow = stagingStateFlow,
        stagingEvidenceFlow = stagingEvidenceFlow,
        stagingLifecycleFlow = stagingLifecycleFlow,
        stagingCurveFlow = stagingCurveFlow,
        formatGlucose = formatGlucose,
        formatTime = formatTime,
        formatAge = formatAge,
        onPromote = onPromote,
        onCancelStaging = onCancelStaging,
        onSensorForgotten = onSensorForgotten,
        presoakMessageFlow = presoakMessageFlow,
        runPresoakAction = runPresoakAction,
        store = store,
        promotionThrewText = { promotionThrew(context, store) },
        modifier = modifier,
        currentDriver = currentDriver,
    )
}

@Preview
@Composable
private fun Libre3StatusScreenPreview() {
    MaterialTheme {
        Libre3StatusScreen(
            onBack = {},
            onOpenLog = {},
            onOpenStart = {},
            onConnect = {},
            isPluginStopped = { false },
            stagingStateFlow = MutableStateFlow(StagingState.ABSENT),
            stagingEvidenceFlow = MutableStateFlow(null),
            stagingLifecycleFlow = MutableStateFlow(null),
            stagingCurveFlow = MutableStateFlow(emptyList()),
            formatGlucose = { mgdl -> mgdl.toString() },
            formatTime = { epochMs -> epochMs.toString() },
            formatAge = { millis -> millis.toString() },
            onPromote = { PromotionResult.Rejected(PromotionRejectReason.STAGING_ABSENT) },
            onCancelStaging = {},
            onSensorForgotten = {},
            presoakMessageFlow = MutableStateFlow(null),
            runPresoakAction = {},
        )
    }
}
