package app.aaps.plugins.source.compose

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.aaps.core.interfaces.source.CgmSensorLifecycle
import app.aaps.core.interfaces.source.CgmStagingEvidence
import app.aaps.core.interfaces.source.PromotionRejectReason
import app.aaps.core.interfaces.source.PromotionResult
import app.aaps.core.interfaces.source.StagingState
import app.aaps.core.ui.compose.stringResource
import app.aaps.plugins.libre3.Libre3CgmDriver
import app.aaps.plugins.libre3.Libre3CgmDrivers
import app.aaps.plugins.libre3.Libre3WarmupState
import app.aaps.plugins.libre3.identity.Libre3SensorStore
import app.aaps.plugins.source.Libre3PresoakPoint
import app.aaps.plugins.source.SourceStrings
import app.aaps.plugins.source.activities.Libre3SessionButtonAction
import app.aaps.plugins.source.activities.forgetSensor
import app.aaps.plugins.source.activities.libre3SessionButtonClick
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Clock

/**
 * Shows which sensor is stored and what the session is doing, and the pre-soak when there is one.
 *
 * One card for the sensor, one for the actions. The screen scrolls, so "Forget this sensor", the
 * only escape from a sensor that can never connect, is never pushed off the bottom of a short
 * screen.
 *
 * Shared code. `Libre3StatusScreen` frames it on Android (with the slot file and the texts of a
 * `Context`), the settings tree on iPhone.
 */
@Composable
internal fun Libre3StatusContent(
    onBack: () -> Unit,
    /** Opens the driver log, or null on a phone that has no log screen: the buttons are then left out. */
    onOpenLog: (() -> Unit)?,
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
    /** The production slot file, the one the NFC step of the production slot writes. */
    store: Libre3SensorStore,
    /**
     * The sentence for a promotion that threw before it returned a result. It reads the production
     * identity from the store after the throw, so it is asked only then.
     */
    promotionThrewText: () -> String,
    modifier: Modifier = Modifier,
    /**
     * The production driver, asked again at every use. A promotion or a plugin restart replaces
     * the instance, so one kept from the first composition would be a retired driver.
     */
    currentDriver: () -> Libre3CgmDriver = { Libre3CgmDrivers.default() },
) {
    var identity by remember { mutableStateOf(store.loadIdentity()) }
    var phase by remember { mutableStateOf(currentDriver().warmupState().phase) }
    var sessionUp by remember { mutableStateOf(currentDriver().isSessionUp()) }
    var connectRefused by rememberSaveable { mutableStateOf(false) }
    var askingToForget by rememberSaveable { mutableStateOf(false) }
    var forgotten by rememberSaveable { mutableStateOf(false) }
    var askingToPromote by rememberSaveable { mutableStateOf(false) }
    var askingToCancelPresoak by rememberSaveable { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }
    var stagingWarmup by remember { mutableStateOf<Libre3WarmupState?>(null) }

    val stagingState by stagingStateFlow.collectAsStateWithLifecycle()
    val stagingEvidence by stagingEvidenceFlow.collectAsStateWithLifecycle()
    val stagingLifecycle by stagingLifecycleFlow.collectAsStateWithLifecycle()
    val stagingCurve by stagingCurveFlow.collectAsStateWithLifecycle()
    val presoakResultText by presoakMessageFlow.collectAsStateWithLifecycle()

    val promoteOk = stringResource(SourceStrings.libre3_presoak_promote_ok)
    val promoteBoundFailed = stringResource(SourceStrings.libre3_presoak_promote_bound_failed)
    val promoteCheckState = stringResource(SourceStrings.libre3_presoak_promote_check_state)
    val promoteFollowUpNoIdentity = stringResource(SourceStrings.libre3_presoak_promote_follow_up_no_identity)
    val promoteRejectedAbsent = stringResource(SourceStrings.libre3_presoak_promote_rejected_absent)
    val promoteRejectedOther = stringResource(SourceStrings.libre3_presoak_promote_rejected_other)
    val presoakCancelled = stringResource(SourceStrings.libre3_presoak_cancel_done)
    val promotePluginStopped = stringResource(SourceStrings.libre3_plugin_stopped)

    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                identity = store.loadIdentity()
                val current = currentDriver()
                phase = current.warmupState().phase
                sessionUp = current.isSessionUp()
                delay(2_000L)
            }
        }
    }

    LaunchedEffect(lifecycleOwner, stagingState) {
        if (stagingState == StagingState.ABSENT) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMs = Clock.System.now().toEpochMilliseconds()
                stagingWarmup = runCatching { Libre3CgmDrivers.stagingOrNull()?.warmupState() }.getOrNull()
                delay(1_000L)
            }
        }
    }

    CgmScaffold(
        title = stringResource(SourceStrings.libre3_status_title),
        onNavigate = onBack,
        modifier = modifier,
        actions = {
            if (onOpenLog != null) {
                IconButton(onClick = onOpenLog) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.List,
                        contentDescription = stringResource(SourceStrings.cgm_driver_log_open),
                    )
                }
            }
        },
    ) {
        CgmLazyColumn {
            item(key = "sensor") {
                val stored = identity
                CgmCard(accent = stored != null) {
                    CgmCardHeader(stringResource(SourceStrings.libre3_status_heading)) {
                        CgmStateChip(state = phase.toUiState(), label = Libre3UiLabels.phaseLabel(phase))
                    }
                    if (stored == null) {
                        Text(
                            text = stringResource(SourceStrings.libre3_status_no_sensor),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(onClick = onOpenStart) {
                            Text(stringResource(SourceStrings.libre3_status_open_start))
                        }
                    } else {
                        CgmKeyValueRow(
                            label = stringResource(SourceStrings.libre3_label_serial),
                            value = stored.serialNumber,
                        )
                        CgmKeyValueRow(
                            label = stringResource(SourceStrings.libre3_label_family),
                            value = Libre3UiLabels.generationLabel(stored.generation),
                        )
                        CgmKeyValueRow(
                            label = stringResource(SourceStrings.cgm_sensor_address),
                            value = stored.bleAddress,
                        )
                        CgmKeyValueRow(
                            label = stringResource(SourceStrings.cgm_session_label),
                            value = stringResource(
                                if (sessionUp) SourceStrings.libre3_status_session_up else SourceStrings.libre3_status_session_down,
                            ),
                        )
                        Button(
                            onClick = {
                                // Connect goes through the plugin, which refuses and logs it when this
                                // build cannot pair.
                                val action = libre3SessionButtonClick(
                                    sessionUp = sessionUp,
                                    pluginStopped = isPluginStopped(),
                                    currentDriver = currentDriver,
                                    connect = { onConnect(stored.bleAddress) },
                                )
                                connectRefused = action == Libre3SessionButtonAction.REFUSED_PLUGIN_STOPPED
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stringResource(
                                    if (sessionUp) SourceStrings.libre3_status_disconnect else SourceStrings.libre3_status_connect
                                )
                            )
                        }
                        if (connectRefused && !sessionUp) {
                            Text(
                                text = stringResource(SourceStrings.libre3_plugin_stopped),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        TextButton(
                            onClick = { askingToForget = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(SourceStrings.libre3_forget_sensor))
                        }
                    }
                }
            }

            if (stagingState != StagingState.ABSENT) {
                item(key = "presoak") {
                    PresoakCard(
                        stagingState = stagingState,
                        stagingEvidence = stagingEvidence,
                        stagingLifecycle = stagingLifecycle,
                        stagingWarmup = stagingWarmup,
                        curve = stagingCurve,
                        nowMs = nowMs,
                        formatGlucose = formatGlucose,
                        formatTime = formatTime,
                        formatAge = formatAge,
                        onPromoteClick = { askingToPromote = true },
                        onCancelClick = { askingToCancelPresoak = true },
                    )
                }
            }

            presoakResultText?.let { message ->
                item(key = "presoakResult") {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (forgotten) {
                item(key = "forgotten") {
                    Text(
                        text = stringResource(SourceStrings.libre3_forget_sensor_done),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item(key = "actions") {
                CgmCard {
                    CgmCardHeader(stringResource(SourceStrings.cgm_actions_heading))
                    OutlinedButton(onClick = onOpenStart, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(SourceStrings.libre3_status_open_start))
                    }
                    if (onOpenLog != null) {
                        OutlinedButton(onClick = onOpenLog, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(SourceStrings.cgm_driver_log_open))
                        }
                    }
                }
            }
        }
    }

    if (askingToForget) {
        AlertDialog(
            onDismissRequest = { askingToForget = false },
            title = { Text(stringResource(SourceStrings.libre3_forget_sensor_title)) },
            text = { Text(stringResource(SourceStrings.libre3_forget_sensor_explain)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        askingToForget = false
                        forgetSensor(currentDriver(), store)
                        identity = null
                        sessionUp = false
                        forgotten = true
                        onSensorForgotten()
                    }
                ) {
                    Text(stringResource(SourceStrings.libre3_forget_sensor_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { askingToForget = false }) {
                    Text(stringResource(SourceStrings.libre3_forget_sensor_cancel))
                }
            },
        )
    }

    // Promotion swaps the sensor that feeds the loop, so it is never one tap away.
    if (askingToPromote) {
        AlertDialog(
            onDismissRequest = { askingToPromote = false },
            title = { Text(stringResource(SourceStrings.libre3_presoak_promote_title)) },
            text = { Text(stringResource(SourceStrings.libre3_presoak_promote_explain)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        askingToPromote = false
                        // Run outside the composition, so turning the phone during the swap
                        // neither cuts it in half nor swallows the answer.
                        runPresoakAction {
                            if (isPluginStopped()) return@runPresoakAction promotePluginStopped
                            // A throw before any PromotionResult must not keep the previous message.
                            // The sentence is the failure, then the production identity read afterwards.
                            when (val result = runCatching { onPromote() }.getOrNull()) {
                                PromotionResult.Ok                  -> promoteOk
                                PromotionResult.OkBoundFailed       -> promoteBoundFailed
                                is PromotionResult.OkFollowUpFailed ->
                                    if (result.productionIdentityPresent) promoteCheckState
                                    else promoteFollowUpNoIdentity
                                is PromotionResult.Rejected         -> when (result.reason) {
                                    PromotionRejectReason.STAGING_ABSENT -> promoteRejectedAbsent
                                    else                                 -> promoteRejectedOther
                                }
                                null                                -> promotionThrewText()
                            }
                        }
                    }
                ) {
                    Text(stringResource(SourceStrings.libre3_presoak_promote_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { askingToPromote = false }) {
                    Text(stringResource(SourceStrings.libre3_presoak_promote_cancel))
                }
            },
        )
    }

    if (askingToCancelPresoak) {
        AlertDialog(
            onDismissRequest = { askingToCancelPresoak = false },
            title = { Text(stringResource(SourceStrings.libre3_presoak_cancel_title)) },
            text = { Text(stringResource(SourceStrings.libre3_presoak_cancel_explain)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        askingToCancelPresoak = false
                        runPresoakAction {
                            onCancelStaging()
                            presoakCancelled
                        }
                    }
                ) {
                    Text(stringResource(SourceStrings.libre3_presoak_cancel_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { askingToCancelPresoak = false }) {
                    Text(stringResource(SourceStrings.libre3_presoak_cancel_dismiss))
                }
            },
        )
    }
}

@Composable
private fun PresoakCard(
    stagingState: StagingState,
    stagingEvidence: CgmStagingEvidence?,
    stagingLifecycle: CgmSensorLifecycle?,
    stagingWarmup: Libre3WarmupState?,
    curve: List<Libre3PresoakPoint>,
    nowMs: Long,
    formatGlucose: (Double) -> String,
    formatTime: (Long) -> String,
    formatAge: (Long) -> String,
    onPromoteClick: () -> Unit,
    onCancelClick: () -> Unit,
) {
    val stateLabel = when (stagingState) {
        StagingState.ABSENT   -> stringResource(SourceStrings.libre3_presoak_state_absent)
        StagingState.WARMUP   -> stringResource(SourceStrings.libre3_presoak_state_warmup)
        StagingState.SETTLING -> stringResource(SourceStrings.libre3_presoak_state_settling)
        StagingState.READY    -> stringResource(SourceStrings.libre3_presoak_state_ready)
    }
    CgmCard {
        CgmCardHeader(stringResource(SourceStrings.libre3_presoak_heading)) {
            CgmStateChip(state = stagingState.toUiState(), label = stateLabel)
        }
        if (stagingState == StagingState.WARMUP) {
            val remainingMs = stagingWarmup?.let {
                Libre3WarmupCountdown.remainingMs(it.toCgmWarmupInfo(), nowMs)
            }
            CgmWarmupRing(
                progress = null,
                state = stagingState.toUiState(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = remainingMs?.let { Libre3WarmupCountdown.format(it) }
                        ?: stringResource(SourceStrings.libre3_warmup_countdown_unknown),
                    style = MaterialTheme.typography.headlineMedium,
                )
            }
            Text(
                text = stringResource(SourceStrings.libre3_presoak_warmup_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Libre3PresoakCurve(points = curve, nowMs = nowMs, formatGlucose = formatGlucose)
        }
        val soakMs = stagingLifecycle?.let { lifecycle ->
            lifecycle.startedAtEpochMs?.let { startedAt -> (nowMs - startedAt).coerceAtLeast(0L) }
                ?: lifecycle.ageMs
        }
        soakMs?.let { millis ->
            CgmKeyValueRow(
                label = stringResource(SourceStrings.libre3_presoak_soak_time),
                value = formatAge(millis),
            )
        }
        CgmKeyValueRow(
            label = stringResource(SourceStrings.libre3_presoak_reading_count),
            value = (stagingEvidence?.validCount ?: 0).toString(),
        )
        val lastValueMgdl = stagingEvidence?.lastValueMgdl
        val lastValueAtMs = stagingEvidence?.lastValueAtEpochMs
        if (lastValueMgdl != null && lastValueAtMs != null) {
            CgmKeyValueRow(
                label = stringResource(SourceStrings.libre3_presoak_last_value),
                value = stringResource(
                    SourceStrings.libre3_presoak_last_value_at,
                    formatGlucose(lastValueMgdl),
                    formatTime(lastValueAtMs),
                ),
            )
        }
        Text(
            text = stringResource(SourceStrings.libre3_presoak_info_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onPromoteClick, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(SourceStrings.libre3_presoak_promote))
        }
        TextButton(onClick = onCancelClick, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(SourceStrings.libre3_presoak_cancel))
        }
    }
}
