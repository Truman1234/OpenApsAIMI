package app.aaps.plugins.source.activities

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.tooling.preview.Preview
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.ui.compose.AapsTheme
import app.aaps.core.ui.compose.LocalPreferences
import app.aaps.core.ui.compose.MetroAppCompatActivity
import app.aaps.plugins.source.compose.Libre3WarmupScreen
import app.aaps.plugins.source.logs.DriverLogFilter
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

/**
 * Warm-up countdown for the Libre 3 session. The screen itself is shared code, see
 * [Libre3WarmupScreen]; this Activity is its Android frame.
 *
 * Same layout rule as the ONE+ warm-up screen: in portrait the ring is the subject and the details
 * sit under it; on a short screen (phone in landscape) the ring moves beside them, which is the only
 * arrangement that fits about 360 dp of height. The screen scrolls either way — the previous plain
 * `Column` drew whatever did not fit past the bottom edge, where it could not be reached.
 */
class Libre3WarmupActivity : MetroAppCompatActivity() {

    @Inject lateinit var preferences: Preferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Other apps may not draw over this screen: an overlay could hide what a tap really does, here on a
        // sensor (start, calibration, pre-soak). Same as ComposeMainActivity. Needs HIDE_OVERLAY_WINDOWS.
        window.setHideOverlayWindows(true)
        setContent {
            CompositionLocalProvider(LocalPreferences provides preferences) {
                AapsTheme {
                    Libre3WarmupScreen(
                        onBack = { finish() },
                        formatTime = { epochMs -> DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(epochMs)) },
                        onOpenLog = {
                            startActivity(
                                Intent(this, CgmDriverLogActivity::class.java)
                                    .putExtra(CgmDriverLogActivity.EXTRA_FILTER, DriverLogFilter.LIBRE3.name)
                            )
                        },
                    )
                }
            }
        }
    }
}

@Preview
@Composable
private fun Libre3WarmupScreenPreview() {
    MaterialTheme {
        Libre3WarmupScreen(onBack = {}, onOpenLog = {}, formatTime = { it.toString() })
    }
}
