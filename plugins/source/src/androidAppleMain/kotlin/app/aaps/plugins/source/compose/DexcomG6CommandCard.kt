package app.aaps.plugins.source.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import app.aaps.core.data.configuration.Constants
import app.aaps.core.data.format.NumberFormat
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.ui.CoreUiStrings
import app.aaps.core.ui.compose.AapsSpacing
import app.aaps.core.ui.compose.dialogs.OkCancelDialog
import app.aaps.core.ui.compose.dialogs.ValueInputDialog
import app.aaps.core.ui.compose.stringResource
import app.aaps.plugins.dexcomg6.G6CommandAnswer
import app.aaps.plugins.dexcomg6.G6CommandKind
import app.aaps.plugins.dexcomg6.G6CommandRequest
import app.aaps.plugins.dexcomg6.G6SensorCode
import app.aaps.plugins.dexcomg6.G6_CALIBRATION_MAX_MGDL
import app.aaps.plugins.dexcomg6.G6_CALIBRATION_MIN_MGDL
import app.aaps.plugins.source.DexcomG6CommandUi
import app.aaps.plugins.source.DexcomG6Commands
import app.aaps.plugins.source.SourceStrings

/** The calibration field starts here when no glucose is shown, in mg/dL. */
private const val DEFAULT_CALIBRATION_MGDL = 100.0

private enum class G6Dialog { NONE, START, STOP, CALIBRATE }

/**
 * Start, stop, and calibration for the G6 transmitter.
 *
 * Nothing is sent at once: the command waits in the driver for the next link (about every five
 * minutes), and the card says so. The answer of the transmitter is shown when it comes.
 * Not shown at all in listen-only mode, where AAPS never writes to the transmitter.
 */
@Composable
internal fun DexcomG6CommandCard(
    commands: DexcomG6CommandUi,
    glucoseMgDl: Int?,
    units: GlucoseUnit,
    onStart: (G6SensorCode) -> G6CommandRequest?,
    onStop: () -> G6CommandRequest?,
    onCalibrate: (Double) -> G6CommandRequest?,
    onCancel: (G6CommandKind) -> Unit,
) {
    if (!commands.available) return
    var dialog by remember { mutableStateOf(G6Dialog.NONE) }
    var result by remember { mutableStateOf<G6CommandRequest?>(null) }
    var noRadio by remember { mutableStateOf(false) }

    fun show(request: G6CommandRequest?) {
        noRadio = request == null
        result = request
        dialog = G6Dialog.NONE
    }

    CgmCard {
        CgmCardHeader(title = stringResource(SourceStrings.dexcom_g6_sensor_title))
        Text(
            text = stringResource(
                if (commands.clockKnown) SourceStrings.dexcom_g6_commands_next_link
                else SourceStrings.dexcom_g6_commands_wait_for_clock,
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        commands.lastAnswer?.let { answer ->
            CgmKeyValueRow(
                label = stringResource(SourceStrings.dexcom_g6_row_last_command),
                value = answerText(answer),
            )
        }
        G6CommandKind.entries.filter { it in commands.pending }.forEach { kind ->
            PendingRow(kind = kind, onCancel = { onCancel(kind) })
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AapsSpacing.medium),
        ) {
            Button(
                onClick = { dialog = G6Dialog.START },
                enabled = commands.canStart,
                modifier = Modifier.weight(1f),
            ) { Text(stringResource(SourceStrings.dexcom_g6_start_sensor)) }
            OutlinedButton(
                onClick = { dialog = G6Dialog.STOP },
                enabled = commands.canStop,
                modifier = Modifier.weight(1f),
            ) { Text(stringResource(SourceStrings.dexcom_g6_stop_sensor)) }
        }
        OutlinedButton(
            onClick = { dialog = G6Dialog.CALIBRATE },
            enabled = commands.canCalibrate,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(SourceStrings.dexcom_g6_calibrate)) }
        val label = if (noRadio) SourceStrings.dexcom_g6_request_no_radio else result?.let { requestLabel(it) }
        if (label != null) {
            Text(
                text = stringResource(label),
                style = MaterialTheme.typography.bodySmall,
                color = if (result == G6CommandRequest.QUEUED) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.error,
            )
        }
    }

    when (dialog) {
        G6Dialog.NONE -> Unit
        G6Dialog.START -> StartDialog(
            onConfirm = { code -> show(onStart(code)) },
            onDismiss = { dialog = G6Dialog.NONE },
        )
        G6Dialog.STOP -> OkCancelDialog(
            title = stringResource(SourceStrings.dexcom_g6_stop_title),
            message = stringResource(SourceStrings.dexcom_g6_stop_message),
            onConfirm = { show(onStop()) },
            onDismiss = { dialog = G6Dialog.NONE },
        )
        G6Dialog.CALIBRATE -> {
            val mmol = units == GlucoseUnit.MMOL
            val startMgDl = glucoseMgDl?.toDouble() ?: DEFAULT_CALIBRATION_MGDL
            ValueInputDialog(
                currentValue = if (mmol) startMgDl / Constants.MMOLL_TO_MGDL else startMgDl,
                valueRange = if (mmol) {
                    (G6_CALIBRATION_MIN_MGDL / Constants.MMOLL_TO_MGDL)..(G6_CALIBRATION_MAX_MGDL / Constants.MMOLL_TO_MGDL)
                } else {
                    G6_CALIBRATION_MIN_MGDL.toDouble()..G6_CALIBRATION_MAX_MGDL.toDouble()
                },
                step = if (mmol) 0.1 else 1.0,
                label = stringResource(SourceStrings.dexcom_g6_calibrate_label),
                summary = stringResource(SourceStrings.dexcom_g6_calibrate_summary),
                unitLabel = if (mmol) CoreUiStrings.mmol else CoreUiStrings.mgdl,
                valueFormat = if (mmol) NumberFormat.DECIMAL_1 else NumberFormat.INTEGER,
                onValueConfirm = { value -> show(onCalibrate(value)) },
                onDismiss = { dialog = G6Dialog.NONE },
            )
        }
    }
}

@Composable
private fun PendingRow(kind: G6CommandKind, onCancel: () -> Unit) {
    val label = when (kind) {
        G6CommandKind.START -> SourceStrings.dexcom_g6_pending_start
        G6CommandKind.STOP -> SourceStrings.dexcom_g6_pending_stop
        G6CommandKind.CALIBRATE -> SourceStrings.dexcom_g6_pending_calibrate
        // The screen never queues a reset, so there is no line for it.
        G6CommandKind.RESET -> return
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onCancel) {
            Text(stringResource(SourceStrings.dexcom_g6_pending_cancel))
        }
    }
}

/** The code field. Empty is a start without a code; anything else has to be a printed factory code. */
@Composable
private fun StartDialog(
    onConfirm: (G6SensorCode) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    val code = DexcomG6Commands.parseCode(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(SourceStrings.dexcom_g6_start_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(AapsSpacing.medium)) {
                Text(stringResource(SourceStrings.dexcom_g6_start_message))
                OutlinedTextField(
                    value = text,
                    onValueChange = { next -> text = next.filter { it.isDigit() }.take(4) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(SourceStrings.dexcom_g6_start_code_label)) },
                    supportingText = {
                        Text(
                            stringResource(
                                if (code == null) SourceStrings.dexcom_g6_start_code_invalid
                                else SourceStrings.dexcom_g6_start_code_hint,
                            ),
                        )
                    },
                    isError = code == null && text.length == 4,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { code?.let(onConfirm) }, enabled = code != null) {
                Text(stringResource(SourceStrings.dexcom_g6_start_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(CoreUiStrings.cancel))
            }
        },
    )
}

@Composable
private fun answerText(answer: G6CommandAnswer): String {
    val code = answer.answer.orEmpty()
    return when (answer.kind) {
        G6CommandKind.START ->
            if (answer.accepted) stringResource(SourceStrings.dexcom_g6_answer_start_ok)
            else stringResource(SourceStrings.dexcom_g6_answer_start_refused, code)
        G6CommandKind.STOP ->
            if (answer.accepted) stringResource(SourceStrings.dexcom_g6_answer_stop_ok)
            else stringResource(SourceStrings.dexcom_g6_answer_stop_refused, code)
        G6CommandKind.CALIBRATE -> stringResource(SourceStrings.dexcom_g6_answer_calibrate_ok)
        G6CommandKind.RESET -> code
    }
}

private fun requestLabel(request: G6CommandRequest): TextRef = when (request) {
    G6CommandRequest.QUEUED -> SourceStrings.dexcom_g6_request_queued
    G6CommandRequest.LISTEN_ONLY -> SourceStrings.dexcom_g6_request_listen_only
    G6CommandRequest.NO_TRANSMITTER_CLOCK -> SourceStrings.dexcom_g6_request_no_clock
    G6CommandRequest.OUT_OF_RANGE -> SourceStrings.dexcom_g6_request_out_of_range
}
