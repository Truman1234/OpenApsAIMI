package app.aaps.plugins.source

import app.aaps.core.interfaces.concurrent.AapsLock
import app.aaps.core.interfaces.concurrent.withLock
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.source.SensorSlot
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.keys.BooleanKey
import app.aaps.core.keys.IntKey
import app.aaps.core.keys.interfaces.PreferenceItem
import app.aaps.core.keys.interfaces.Preferences
import app.aaps.core.keys.interfaces.TextRef
import app.aaps.core.keys.interfaces.withCompose
import app.aaps.core.ui.CoreUiStrings
import app.aaps.core.ui.compose.ComposeScreenContent
import app.aaps.plugins.libre3.Libre3CgmDriver
import app.aaps.plugins.libre3.Libre3IosPlatform
import app.aaps.plugins.libre3.Libre3LogMarkers
import app.aaps.plugins.libre3.Libre3WarmupState
import app.aaps.plugins.libre3.identity.Libre3SensorStore
import app.aaps.plugins.libre3.nfc.Libre3NfcReaderIos
import app.aaps.plugins.libre3.nfc.Libre3NfcScanResult
import app.aaps.plugins.libre3.nfc.Libre3NfcSession
import app.aaps.plugins.source.compose.Libre3IosStartScreen
import app.aaps.plugins.source.keys.Libre3IntentKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import kotlin.time.Clock

/**
 * [Libre3Host] on iPhone.
 *
 * ## What is there
 *
 * The driver is shared code: the same `Libre3CgmDriverReal` runs the connect, the handshake, the
 * read loop and the reconnect ladder on both phones. What the phone owns is answered here:
 *
 * - [attachPlatform] hands the driver the one `Libre3IosPlatform` of this process, over
 *   CoreBluetooth with the Libre 3 restore identifier. One object for both slots, because a second
 *   one would open a second central on the same identifier.
 * - [slotStore] is a real store in `NSUserDefaults`, built **without** the central, so reading a
 *   stored sensor never asks for Bluetooth.
 * - The NFC step runs in the system NFC sheet, through [Libre3NfcReaderIos], on the Start screen of
 *   [screenItems].
 * - [setSessionServiceWanted] has no iPhone equivalent: it writes one line rather than pretending
 *   the session is protected. The `bluetooth-central` background mode is what keeps a connected
 *   sensor waking the app.
 * - [showWarmup] and [alert] go to the shared [NotificationManager], which shows a card in the app
 *   and an iOS notification. Every post is a banner on iPhone, so [Libre3IosNotices] posts a
 *   message only when it changes.
 * - [onReadingStored] arms the missed-reading alarm as a local notification, so a suspended app
 *   still tells the person when readings stop. See `DexcomOnePlusMissedReadingAlarm`.
 *
 * ## What is not there yet
 *
 * - **Nothing has met a sensor on iPhone.** The NFC frames and the Bluetooth handshake are the same
 *   shared code as on Android, but this phone has not run them against a real Libre 3.
 * - **No pre-soak slot.** The Start screen starts only the sensor that feeds the loop. The pre-soak
 *   comes with the status screen, which owns the promotion. Until then [showWarmup] for the pre-soak
 *   slot only writes a log line.
 *
 * [platformNote] says the limits that matter to the person, in the place they switch the plugin on.
 */
@ContributesBinding(AppScope::class, binding = binding<Libre3Host>())
@SingleIn(AppScope::class)
@Inject
class Libre3IosHost(
    private val aapsLogger: AAPSLogger,
    // Functions, not the types: the plugin is built with this host, so nothing the plugin graph
    // needs may be pulled in while the host itself is built.
    private val notificationManager: () -> NotificationManager,
    private val rh: () -> TextResolver,
    private val dateUtil: () -> DateUtil,
    private val preferences: () -> Preferences,
) : Libre3Host {

    /**
     * Built on first use, never while the dependency graph is being assembled.
     *
     * Building it opens a `CBCentralManager`, which is what raises the Bluetooth permission prompt.
     * Only the driver asks for it, and only when it connects.
     */
    private val platform: Libre3IosPlatform by lazy { Libre3IosPlatform() }

    override val platformNote: TextRef = SourceStrings.libre3_ios_caution

    override fun attachPlatform(driver: Libre3CgmDriver) {
        driver.attach(platform)
    }

    override fun slotStore(namespace: String?): Libre3SensorStore = Libre3SensorStore(namespace)

    override fun setSessionServiceWanted(wanted: Boolean): Throwable? {
        aapsLogger.info(
            LTag.BGSOURCE,
            "${Libre3LogMarkers.SESSION}: iPhone has no foreground service, wanted=$wanted changed nothing",
        )
        return null
    }

    /** Decides which warm-up states become a message; see [Libre3IosNotices]. */
    private val notices = Libre3IosNotices()

    /**
     * [showWarmup] is called from the driver's threads and from the plugin, and [onReadingStored]
     * from the plugin's IO scope; their state is changed one caller at a time.
     */
    private val noticesLock = AapsLock()

    private val missedReadingAlarm by lazy {
        DexcomOnePlusMissedReadingAlarm(
            aapsLogger = aapsLogger,
            identifier = DexcomOnePlusMissedReadingAlarm.LIBRE3_IDENTIFIER,
            logMarker = "LIBRE3",
        )
    }

    /** Time of the newest reading that armed [missedReadingAlarm], so an older one cannot move it back. */
    private var newestReadingMs = 0L

    override fun showWarmup(slot: SensorSlot, state: Libre3WarmupState) {
        if (slot == SensorSlot.STAGING) {
            // Not reachable from the iPhone screens yet, see the class comment. Written down so a
            // pre-soak that runs anyway is still visible in the log.
            aapsLogger.info(LTag.BGSOURCE, "${Libre3LogMarkers.PRESOAK}: warm-up phase=${state.phase}, no iPhone message for the pre-soak yet")
            return
        }
        val decision = noticesLock.withLock { notices.decide(state, nowMs()) }
        when (decision) {
            is Libre3IosNotices.Decision.Post -> {
                val text = decision.endsAtMs?.let { rh().gs(decision.text, dateUtil().timeString(it)) } ?: rh().gs(decision.text)
                notificationManager().post(WARMUP_NOTICE_ID, text)
                aapsLogger.info(LTag.BGSOURCE, "${Libre3LogMarkers.WARMUP}: phase=${state.phase} posted to the person")
            }

            Libre3IosNotices.Decision.Dismiss -> notificationManager().dismiss(WARMUP_NOTICE_ID)
            Libre3IosNotices.Decision.Keep    -> Unit
        }
    }

    override fun cancelWarmup(slot: SensorSlot) {
        if (slot == SensorSlot.STAGING) return
        noticesLock.withLock { notices.reset() }
        notificationManager().dismiss(WARMUP_NOTICE_ID)
    }

    override fun alert(message: String) {
        aapsLogger.warn(LTag.BGSOURCE, "${Libre3LogMarkers.SESSION}: alert to the person: $message")
        notificationManager().post(ALERT_NOTICE_ID, message)
    }

    /**
     * Moves the missed-reading alarm to "this reading + stale limit".
     *
     * Reads the same two settings as `LocalAlertUtils.checkStaleBGAlert`: whether the alarm is on,
     * and the stale limit. With the alarm off, an armed one is taken down.
     */
    override fun onReadingStored(timestampMs: Long) {
        val prefs = preferences()
        if (!prefs.get(BooleanKey.AlertMissedBgReading)) {
            missedReadingAlarm.disarm()
            return
        }
        // A backfilled reading is older than the newest one and must not pull the alarm earlier.
        val newest = noticesLock.withLock {
            if (timestampMs <= newestReadingMs) {
                false
            } else {
                newestReadingMs = timestampMs
                true
            }
        }
        if (!newest) return
        val delaySeconds = DexcomOnePlusMissedReadingAlarm.delaySeconds(
            readingAtMs = timestampMs,
            nowMs = nowMs(),
            enabled = true,
            staleLimitMinutes = prefs.get(IntKey.AlertsStaleDataThreshold),
        ) ?: return
        val resolver = rh()
        missedReadingAlarm.arm(
            delaySeconds = delaySeconds,
            title = resolver.gs(CoreUiStrings.urgent_alarm),
            text = resolver.gs(CoreUiStrings.missed_bg_readings),
            breakThroughFocus = prefs.get(BooleanKey.AlertOverrideDoNotDisturb),
        )
    }

    override fun cancelMissedReadingAlarm() {
        noticesLock.withLock { newestReadingMs = 0L }
        missedReadingAlarm.disarm()
    }

    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    /**
     * The one NFC reader of this host, built when the Start screen first needs it.
     *
     * It writes the production slot only, see the class comment. The veto stops a scan of a sensor
     * the pre-soak slot already holds, before anything is sent to it.
     */
    private var reader: Libre3NfcReaderIos? = null

    private fun reader(plugin: Libre3NativePlugin): Libre3NfcReaderIos =
        reader ?: Libre3NfcReaderIos(
            Libre3NfcSession(
                store = { slotStore(null) },
                veto = { serial -> plugin.isStagingSensor(serial, mac = null) },
            ),
        ).also { reader = it }

    /**
     * What to do with a sensor the NFC step has just stored. The same steps as
     * `Libre3StartActivity.onSensorScanned` for the production slot.
     *
     * @return the text that says why the sensor was not started, or null when it was.
     */
    private fun onSensorScanned(plugin: Libre3NativePlugin, result: Libre3NfcScanResult): TextRef? {
        // Also while the plugin is stopped: the repeat guard must be ready for the new sensor.
        plugin.onSensorChanged()
        // The sensor is stored, and the next start of the plugin connects it.
        if (plugin.isStopped()) return SourceStrings.libre3_plugin_stopped_sensor_saved
        if (result.readyForBle) plugin.connectStoredSensor(result.identity.bleAddress)
        return null
    }

    /**
     * The Start screen, inside the settings tree through [withCompose], which is how every other
     * shared screen reaches iOS. Status and Warm-up are not here yet; see the class comment.
     */
    override fun screenItems(plugin: Libre3NativePlugin): List<PreferenceItem> = listOf(
        Libre3IntentKey.Start.withCompose(
            ComposeScreenContent { onBack ->
                Libre3IosStartScreen(
                    reader = reader(plugin),
                    onSensorScanned = { result -> onSensorScanned(plugin, result) },
                    onBack = onBack,
                )
            },
        ),
    )

    internal companion object {

        /** The card for warm-up and connection messages. */
        val WARMUP_NOTICE_ID = NotificationId.LIBRE3_IOS_WARMUP

        /** The card for [alert]. */
        val ALERT_NOTICE_ID = NotificationId.LIBRE3_IOS_ALERT
    }
}
