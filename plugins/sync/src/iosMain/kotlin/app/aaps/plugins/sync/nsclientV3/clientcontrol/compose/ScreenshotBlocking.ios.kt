package app.aaps.plugins.sync.nsclientV3.clientcontrol.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationUserDidTakeScreenshotNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.UIKit.UIColor
import platform.UIKit.UIScreen
import platform.UIKit.UIScreenCapturedDidChangeNotification
import platform.UIKit.UIView
import platform.UIKit.UIViewAutoresizingFlexibleHeight
import platform.UIKit.UIViewAutoresizingFlexibleWidth
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.systemBackgroundColor
import platform.darwin.NSObjectProtocol

/**
 * Everything iOS allows to keep the PIN out of pictures. It does not block a screenshot.
 *
 * There is no FLAG_SECURE on Apple platforms, and Apple offers no API that blocks a screenshot.
 * The old trick with a secure text field is not an API, and it is reported not to work on iOS 26.
 * So [ScreenProtection.blocked] stays false and the caller warns. What iOS does allow, this does:
 *
 * - **App switcher:** iOS takes a picture of the app for the app switcher when it leaves the
 *   front. On `willResignActive` the windows are covered with a plain view, so that picture shows
 *   no PIN. The cover goes away on `didBecomeActive`.
 * - **Recording, mirroring, screen sharing:** `UIScreen.isCaptured` says when this happens. The
 *   caller gets [ScreenProtection.captured] and hides the PIN for as long as it is true.
 * - **Screenshot:** iOS reports it after the fact. The caller gets
 *   [ScreenProtection.screenshotTaken] and tells the user to delete it.
 *
 * All of it only while the caller is on screen, and everything is undone when it leaves.
 */
@Composable
actual fun protectScreenWhileVisible(): ScreenProtection {
    var captured by remember { mutableStateOf(isScreenCaptured()) }
    var screenshotTaken by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        val covers = mutableListOf<UIView>()
        val center = NSNotificationCenter.defaultCenter
        fun observe(name: String?, action: () -> Unit): NSObjectProtocol =
            center.addObserverForName(name = name, `object` = null, queue = NSOperationQueue.mainQueue, usingBlock = { action() })

        val observers = listOf(
            observe(UIApplicationWillResignActiveNotification) {
                if (covers.isEmpty()) covers += appWindows().map { coverWindow(it) }
            },
            observe(UIApplicationDidBecomeActiveNotification) {
                covers.forEach { it.removeFromSuperview() }
                covers.clear()
            },
            observe(UIScreenCapturedDidChangeNotification) { captured = isScreenCaptured() },
            observe(UIApplicationUserDidTakeScreenshotNotification) { screenshotTaken = true }
        )
        onDispose {
            observers.forEach { center.removeObserver(it) }
            covers.forEach { it.removeFromSuperview() }
            covers.clear()
        }
    }
    return ScreenProtection(blocked = false, captured = captured, screenshotTaken = screenshotTaken)
}

/**
 * True while the screen is recorded, mirrored or shared.
 *
 * `UIScreen.isCaptured` is deprecated since iOS 18 in favour of the scene's `sceneCaptureState`,
 * but it still works and needs no view to ask. It reports the same thing for the main screen.
 */
@Suppress("DEPRECATION")
private fun isScreenCaptured(): Boolean = UIScreen.mainScreen.isCaptured()

private fun appWindows(): List<UIWindow> =
    UIApplication.sharedApplication.connectedScenes
        .mapNotNull { it as? UIWindowScene }
        .flatMap { scene -> scene.windows.mapNotNull { it as? UIWindow } }

/** Puts a plain view over the whole [window], above everything in it, and returns that view. */
@OptIn(ExperimentalForeignApi::class)
private fun coverWindow(window: UIWindow): UIView {
    val cover = UIView(frame = window.bounds)
    cover.backgroundColor = UIColor.systemBackgroundColor
    cover.autoresizingMask = UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
    window.addSubview(cover)
    return cover
}
