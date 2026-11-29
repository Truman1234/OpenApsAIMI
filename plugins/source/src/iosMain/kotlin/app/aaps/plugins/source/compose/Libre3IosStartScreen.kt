package app.aaps.plugins.source.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.aaps.core.interfaces.source.SensorSlot
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.ui.compose.AapsSpacing
import app.aaps.core.ui.compose.stringResource
import app.aaps.plugins.libre3.nfc.Libre3NfcFailure
import app.aaps.plugins.libre3.nfc.Libre3NfcOutcome
import app.aaps.plugins.libre3.nfc.Libre3NfcReaderIos
import app.aaps.plugins.libre3.nfc.Libre3NfcScanResult
import app.aaps.plugins.libre3.nfc.Libre3NfcSheetTexts
import app.aaps.plugins.source.SourceStrings

/**
 * Starting a Libre 3 on iPhone.
 *
 * The iPhone partner of `Libre3StartActivity`, with the same words and the same order. Two things
 * are different, and both come from iOS:
 *
 * - **The scan starts with a button.** Android reads NFC by itself while the screen is open. iOS
 *   reads NFC only inside its own system sheet, and an app may open that sheet only when the person
 *   asks for it.
 * - **There is no permission step.** CoreNFC needs no permission, and CoreBluetooth asks by itself
 *   the first time the driver uses Bluetooth.
 *
 * The screen also asks **which slot** the scan is for, as on Android. That is the most safety
 * relevant line of the feature: a pre-soak sensor written into the production file would throw away
 * the keys of the sensor on the arm. The host chooses the store from the same value that this screen
 * shows, see `Libre3IosHost`.
 *
 * @param reader the one NFC reader of the host. The store it writes is chosen there, so this screen
 *   can never send a scan into the wrong slot file.
 * @param slot the slot the next scan writes into.
 * @param onSlotChange asked when the person picks the other slot.
 * @param onScanStart asked with the shown slot right before the NFC sheet opens, so the host writes
 *   the store of exactly that slot.
 * @param onSensorScanned what to do with a sensor the NFC step has just stored, with the slot the
 *   scan was started for. Returns the text that says why it was not started, or null when it was.
 */
@Composable
internal fun Libre3IosStartScreen(
    reader: Libre3NfcReaderIos,
    slot: SensorSlot,
    onSlotChange: (SensorSlot) -> Unit,
    onScanStart: (SensorSlot) -> Unit,
    onSensorScanned: (SensorSlot, Libre3NfcScanResult) -> TextRef?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val window = rememberCgmWindow()
    var scanned by remember { mutableStateOf<Libre3NfcScanResult?>(null) }
    var failure by remember { mutableStateOf<Libre3NfcFailure?>(null) }
    var refusal by remember { mutableStateOf<TextRef?>(null) }
    var closedWithoutScan by remember { mutableStateOf(false) }
    var nfcAvailable by remember { mutableStateOf(reader.isAvailable()) }

    // The words on the system sheet. Read here, in the composition, because the sheet itself is not
    // a composable and cannot look up a string.
    val prompt = stringResource(SourceStrings.libre3_ios_scan_sheet_hint)
    val done = stringResource(SourceStrings.libre3_scan_ready)
    val failureTexts = Libre3NfcFailure.entries.associateWith { Libre3UiLabels.nfcFailureLabel(it) }

    // A sheet that is still open when the person leaves the screen is closed, so no scan runs for a
    // screen nobody looks at.
    DisposableEffect(reader) {
        onDispose { reader.cancel() }
    }

    val changeSlot: (SensorSlot) -> Unit = { wanted ->
        scanned = null
        failure = null
        refusal = null
        closedWithoutScan = false
        onSlotChange(wanted)
    }

    val startScan: () -> Unit = {
        failure = null
        refusal = null
        closedWithoutScan = false
        // The slot this scan is for is fixed here, at the tap. The sheet covers the screen, so the
        // person cannot pick the other slot while it is open.
        val scanSlot = slot
        onScanStart(scanSlot)
        val texts = Libre3NfcSheetTexts(
            prompt = prompt,
            done = done,
            failureText = { failureTexts.getValue(it) },
        )
        nfcAvailable = reader.start(texts) { outcome ->
            when (outcome) {
                is Libre3NfcOutcome.Stored -> {
                    scanned = outcome.result
                    refusal = onSensorScanned(scanSlot, outcome.result)
                }

                is Libre3NfcOutcome.Failed -> failure = outcome.failure
                is Libre3NfcOutcome.Closed -> closedWithoutScan = true
            }
        }
    }

    val currentStep = when {
        !nfcAvailable   -> 0
        scanned == null -> 1
        else            -> 2
    }

    CgmScaffold(
        title = stringResource(SourceStrings.libre3_start_title),
        onNavigate = onBack,
        modifier = modifier,
        navIcon = CgmNavIcon.Close,
    ) {
        CgmLazyColumn {
            item(key = "stepper") {
                CgmStepper(
                    currentStep = currentStep,
                    labels = listOf(
                        stringResource(SourceStrings.libre3_step_nfc),
                        stringResource(SourceStrings.libre3_step_scan),
                        stringResource(if (slot == SensorSlot.STAGING) SourceStrings.libre3_step_presoak else SourceStrings.libre3_step_warmup),
                    ),
                    compact = window.width == CgmWidth.Compact,
                )
            }

            item(key = "slot") {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = slot == SensorSlot.PRODUCTION,
                        onClick = { changeSlot(SensorSlot.PRODUCTION) },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    ) {
                        Text(stringResource(SourceStrings.libre3_slot_production_short))
                    }
                    SegmentedButton(
                        selected = slot == SensorSlot.STAGING,
                        onClick = { changeSlot(SensorSlot.STAGING) },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    ) {
                        Text(stringResource(SourceStrings.libre3_slot_staging_short))
                    }
                }
            }

            item(key = "state") {
                val result = scanned
                val problem = failure
                val notStarted = refusal
                when {
                    notStarted != null -> CgmCard(tone = CgmCardTone.Warning) {
                        CgmCardHeader(stringResource(SourceStrings.libre3_scan_problem))
                        Text(text = stringResource(notStarted), style = MaterialTheme.typography.bodyMedium)
                    }

                    result != null     -> CgmCard(accent = true) {
                        CgmCardHeader(stringResource(SourceStrings.libre3_scan_ready)) {
                            CgmStateChip(
                                state = CgmUiState.Ready,
                                label = stringResource(SourceStrings.libre3_phase_ready),
                            )
                        }
                        Text(
                            text = stringResource(
                                SourceStrings.libre3_start_scanned,
                                result.identity.serialNumber,
                                Libre3UiLabels.generationLabel(result.identity.generation),
                            ),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = stringResource(
                                if (slot == SensorSlot.STAGING) SourceStrings.libre3_presoak_done_note
                                else SourceStrings.libre3_start_done_note
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    !nfcAvailable      -> CgmCard(tone = CgmCardTone.Warning) {
                        CgmCardHeader(stringResource(SourceStrings.libre3_scan_heading))
                        Text(
                            text = stringResource(SourceStrings.libre3_ios_nfc_unavailable),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    else               -> CgmCard(tone = if (problem != null) CgmCardTone.Warning else CgmCardTone.Neutral) {
                        CgmCardHeader(
                            stringResource(if (problem != null) SourceStrings.libre3_scan_problem else SourceStrings.libre3_scan_heading),
                        )
                        when {
                            problem != null   -> {
                                Text(text = Libre3UiLabels.nfcFailureLabel(problem), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = stringResource(SourceStrings.libre3_scan_retry_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            closedWithoutScan -> Text(
                                text = stringResource(SourceStrings.libre3_ios_scan_closed),
                                style = MaterialTheme.typography.bodyMedium,
                            )

                            else              -> Text(
                                text = stringResource(SourceStrings.libre3_start_scan_hint),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                        Button(onClick = startScan, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(SourceStrings.libre3_status_open_start))
                        }
                    }
                }
            }

            item(key = "help") {
                Column(verticalArrangement = Arrangement.spacedBy(AapsSpacing.large)) {
                    if (slot == SensorSlot.STAGING) {
                        CgmHelpCard(
                            title = stringResource(SourceStrings.libre3_presoak_wear_cost_title),
                            tone = CgmCardTone.Warning,
                            expandedByDefault = true,
                        ) {
                            Text(text = stringResource(SourceStrings.libre3_presoak_wear_cost), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    CgmHelpCard(title = stringResource(SourceStrings.libre3_help_how_to_start)) {
                        Text(text = stringResource(SourceStrings.libre3_start_steps), style = MaterialTheme.typography.bodyMedium)
                    }
                    CgmHelpCard(
                        title = stringResource(SourceStrings.libre3_help_before_scanning),
                        tone = CgmCardTone.Warning,
                    ) {
                        Text(text = stringResource(SourceStrings.libre3_start_conflict_warning), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
