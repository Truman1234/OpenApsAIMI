package app.aaps.plugins.source.compose

import androidx.compose.runtime.Composable
import app.aaps.core.ui.compose.stringResource
import app.aaps.plugins.libre3.Libre3WarmupState
import app.aaps.plugins.libre3.nfc.Libre3NfcFailure
import app.aaps.plugins.source.SourceStrings

/**
 * Turns what the driver reports into words the user can read.
 *
 * The driver module has no strings of its own on purpose, so nothing it says can reach a screen
 * untranslated. Every value it reports is turned into a string resource here.
 *
 * Shared code, so the Android Activities and the iPhone screens use the same words.
 */
object Libre3UiLabels {

    @Composable
    fun phaseLabel(phase: Libre3WarmupState.Phase): String = stringResource(
        when (phase) {
            Libre3WarmupState.Phase.IDLE         -> SourceStrings.libre3_phase_idle
            Libre3WarmupState.Phase.PAIRING      -> SourceStrings.libre3_phase_pairing
            Libre3WarmupState.Phase.CONNECTING   -> SourceStrings.libre3_phase_connecting
            Libre3WarmupState.Phase.RECONNECTING -> SourceStrings.libre3_phase_reconnecting
            Libre3WarmupState.Phase.WARMING      -> SourceStrings.libre3_phase_warming
            Libre3WarmupState.Phase.READY        -> SourceStrings.libre3_phase_ready
            Libre3WarmupState.Phase.FAILED       -> SourceStrings.libre3_phase_failed
        }
    )

    @Composable
    fun nfcFailureLabel(failure: Libre3NfcFailure): String = stringResource(
        when (failure) {
            Libre3NfcFailure.NOT_A_LIBRE3_SENSOR    -> SourceStrings.libre3_nfc_not_a_sensor
            Libre3NfcFailure.SENSOR_REFUSED         -> SourceStrings.libre3_nfc_sensor_refused
            Libre3NfcFailure.LINK_LOST              -> SourceStrings.libre3_nfc_link_lost
            Libre3NfcFailure.PHONE_STORAGE_FAILED   -> SourceStrings.libre3_nfc_storage_failed
            Libre3NfcFailure.SAME_SENSOR_OTHER_SLOT -> SourceStrings.libre3_nfc_same_sensor_other_slot
        }
    )

    /** "Libre 3" or "Libre 3 Plus", from what the sensor said over NFC. */
    @Composable
    fun generationLabel(generation: Int): String =
        stringResource(if (generation >= 1) SourceStrings.libre3_family_plus else SourceStrings.libre3_family_three)
}
