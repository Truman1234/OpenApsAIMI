package app.aaps.plugins.sync.nsclientV3.clientcontrol.compose

import androidx.compose.runtime.Composable

/**
 * What the platform does to keep a secret on screen out of pictures, as far as it can.
 *
 * Used by the pairing screens, which put the PIN or a QR code on display. That PIN wraps the shared
 * secret a paired client signs commands with, so a screenshot sitting in a gallery or a cloud
 * backup is a real exposure, not a cosmetic one.
 */
class ScreenProtection(
    /**
     * Screenshots and screen recordings are blocked. Android can do this (FLAG_SECURE), Apple
     * platforms and the desktop cannot, and a screen showing a secret has to be able to tell the
     * difference and warn the user.
     */
    val blocked: Boolean,
    /** The screen is recorded, mirrored or shared right now. Hide the secret while this is true. */
    val captured: Boolean = false,
    /** A screenshot was taken while the caller was on screen. */
    val screenshotTaken: Boolean = false
)

/**
 * Protects the screen while this composable is in composition, and reports what was done.
 *
 * Not Unit: returning nothing would let a platform imply a protection it does not have - the exact
 * silent-no-op failure this codebase avoids elsewhere.
 */
@Composable
expect fun protectScreenWhileVisible(): ScreenProtection
