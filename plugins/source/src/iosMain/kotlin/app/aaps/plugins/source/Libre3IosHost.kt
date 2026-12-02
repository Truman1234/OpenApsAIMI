package app.aaps.plugins.source

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.aaps.core.interfaces.concurrent.AapsLock
import app.aaps.core.interfaces.concurrent.withLock
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.profile.ProfileUtil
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
import app.aaps.plugins.libre3.Libre3CgmDrivers
import app.aaps.plugins.libre3.Libre3CgmDriver
import app.aaps.plugins.libre3.Libre3IosLog
import app.aaps.plugins.libre3.Libre3IosPlatform
import app.aaps.plugins.libre3.Libre3LogMarkers
import app.aaps.plugins.libre3.Libre3WarmupState
import app.aaps.plugins.libre3.identity.Libre3SensorStore
import app.aaps.plugins.libre3.nfc.Libre3NfcReaderIos
import app.aaps.plugins.libre3.nfc.Libre3NfcScanResult
import app.aaps.plugins.libre3.nfc.Libre3NfcSession
import app.aaps.plugins.source.compose.Libre3IosStartScreen
import app.aaps.plugins.source.compose.Libre3IosStatusScreen
import app.aaps.plugins.source.compose.Libre3WarmupScreen
import app.aaps.plugins.source.compose.formatSensorAge
import app.aaps.plugins.source.keys.Libre3IntentKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding
import kotlin.concurrent.Volatile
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
 *   [screenItems]. Status and Warm-up are the shared screens Android shows in its Activities.
 * - [setSessionServiceWanted] has no iPhone equivalent: it writes one line rather than pretending
 *   the session is protected. The `bluetooth-central` background mode is what keeps a connected
 *   sensor waking the app.
 * - [showWarmup] and [alert] go to the shared [NotificationManager], which shows a card in the app
 *   and an iOS notification. Every post is a banner on iPhone, so [Libre3IosNotices] posts a
 *   message only when it changes.
 * - [onReadingStored] arms the missed-reading alarm as a local notification, so a suspended app
 *   still tells the person when readings stop. See `DexcomOnePlusMissedReadingAlarm`.
 * - The driver's own log lines go to aaps.log through [Libre3IosLog], set when this host is built.
 *
 * ## What is not there yet
 *
 * - **Nothing has met a sensor on iPhone.** The NFC frames and the Bluetooth handshake are the same
 *   shared code as on Android, but this phone has not run them against a real Libre 3.
 * - **No driver log screen.** The status and warm-up screens leave the log buttons out.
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
    private val profileUtil: () -> ProfileUtil,
) : Libre3Host {

    init {
        // The shared driver logs through `libre3LogWrite`; on iPhone that needs the AAPS logger, or
        // its lines would only reach the Xcode console and never aaps.log.
        Libre3IosLog.logger = aapsLogger
    }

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

    /** Decides which warm-up states of the production sensor become a message; see [Libre3IosNotices]. */
    private val notices = Libre3IosNotices(Libre3IosNotices.Texts.PRODUCTION)

    /** The same for the pre-soak sensor, with its own words and its own card. */
    private val presoakNotices = Libre3IosNotices(Libre3IosNotices.Texts.PRESOAK)

    private fun noticesOf(slot: SensorSlot) = if (slot == SensorSlot.STAGING) presoakNotices else notices

    private fun cardOf(slot: SensorSlot) = if (slot == SensorSlot.STAGING) PRESOAK_NOTICE_ID else WARMUP_NOTICE_ID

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
        val decision = noticesLock.withLock { noticesOf(slot).decide(state, nowMs()) }
        when (decision) {
            is Libre3IosNotices.Decision.Post -> {
                val text = decision.endsAtMs?.let { rh().gs(decision.text, dateUtil().timeString(it)) } ?: rh().gs(decision.text)
                notificationManager().post(cardOf(slot), text)
                aapsLogger.info(LTag.BGSOURCE, "${Libre3LogMarkers.WARMUP}: slot=$slot phase=${state.phase} posted to the person")
            }

            Libre3IosNotices.Decision.Dismiss -> notificationManager().dismiss(cardOf(slot))
            Libre3IosNotices.Decision.Keep    -> Unit
        }
    }

    override fun cancelWarmup(slot: SensorSlot) {
        noticesLock.withLock { noticesOf(slot).reset() }
        notificationManager().dismiss(cardOf(slot))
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
     * Which slot the next NFC scan writes into.
     *
     * ⚠️ This is what protects the sensor that feeds the loop, as `Libre3StartActivity.slot` does on
     * Android. The NFC step stores into the file of this slot, and writing a pre-soak sensor into
     * the production file would throw away the keys of the sensor on the arm. The Start screen
     * writes it in the same call that changes what it shows, writes it again with the shown slot
     * right before the NFC sheet opens, and every new Start screen sets it back to production, so
     * the value is never one the person did not see. What happens after the scan uses the slot the
     * scan was started for, not this field.
     */
    @Volatile
    private var startSlot = SensorSlot.PRODUCTION

    /**
     * The one NFC reader of this host, built when the Start screen first needs it.
     *
     * Built once, never per slot: the store follows [startSlot] through the supplier instead. The
     * veto stops a scan of a sensor the other slot already holds, before anything is sent to it.
     */
    private var reader: Libre3NfcReaderIos? = null

    private fun reader(plugin: Libre3NativePlugin): Libre3NfcReaderIos =
        reader ?: Libre3NfcReaderIos(
            Libre3NfcSession(
                store = { slotStore(Libre3CgmDrivers.storeNamespace(startSlot)) },
                veto = { serial -> sensorHeldByOtherSlot(plugin, serial) },
            ),
        ).also { reader = it }

    /** Is this sensor already held by the slot the person is not starting? */
    private fun sensorHeldByOtherSlot(plugin: Libre3NativePlugin, serial: String): Boolean = when (startSlot) {
        SensorSlot.PRODUCTION -> plugin.isStagingSensor(serial, mac = null)
        SensorSlot.STAGING    -> plugin.isProductionSensor(serial, mac = null)
    }

    /**
     * What to do with a sensor the NFC step has just stored, told apart by slot. The same steps as
     * `Libre3StartActivity.onSensorScanned`.
     *
     * @return the text that says why the sensor was not started, or null when it was.
     */
    private fun onSensorScanned(plugin: Libre3NativePlugin, slot: SensorSlot, result: Libre3NfcScanResult): TextRef? = when (slot) {
        SensorSlot.PRODUCTION -> {
            // Also while the plugin is stopped: the repeat guard must be ready for the new sensor.
            plugin.onSensorChanged()
            when {
                // The sensor is stored, and the next start of the plugin connects it.
                plugin.isStopped() -> SourceStrings.libre3_plugin_stopped_sensor_saved
                else               -> {
                    if (result.readyForBle) plugin.connectStoredSensor(result.identity.bleAddress)
                    null
                }
            }
        }

        SensorSlot.STAGING    -> when {
            plugin.isStopped()                   -> SourceStrings.libre3_plugin_stopped
            // Never onSensorChanged() here: it resets the process wide repeat guard, and the next
            // reading of the sensor that feeds the loop would then look new.
            plugin.beginStaging(result.identity) -> {
                if (result.readyForBle) plugin.connectStagingSensor(result.identity.bleAddress)
                null
            }

            else                                 -> SourceStrings.libre3_staging_is_production
        }
    }

    /** The Start screen with its slot, shared by the Start entry and the status screen. */
    @Composable
    private fun StartScreen(plugin: Libre3NativePlugin, onBack: () -> Unit) {
        var slot by remember { mutableStateOf(SensorSlot.PRODUCTION) }
        // A new Start screen always begins on production, and leaving it sets production back, so
        // a later scan can never inherit a pre-soak choice the person no longer sees.
        DisposableEffect(Unit) {
            startSlot = SensorSlot.PRODUCTION
            onDispose { startSlot = SensorSlot.PRODUCTION }
        }
        Libre3IosStartScreen(
            reader = reader(plugin),
            slot = slot,
            onSlotChange = { wanted ->
                startSlot = wanted
                slot = wanted
            },
            onScanStart = { scanSlot -> startSlot = scanSlot },
            onSensorScanned = { scanSlot, result -> onSensorScanned(plugin, scanSlot, result) },
            onBack = onBack,
        )
    }

    /** What the status screen says when a promotion threw before it returned a result. */
    private fun promotionThrewText(store: Libre3SensorStore): String {
        val resolver = rh()
        return runCatching { store.loadIdentity()?.serialNumber }.fold(
            onSuccess = { serial ->
                resolver.gs(SourceStrings.libre3_presoak_promote_threw, serial ?: resolver.gs(SourceStrings.libre3_presoak_promote_threw_none))
            },
            onFailure = { resolver.gs(SourceStrings.libre3_presoak_promote_threw_unreadable) },
        )
    }

    /**
     * Status, Start and Warm-up, inside the settings tree through [withCompose], which is how every
     * other shared screen reaches iOS. Status and Warm-up are the shared screens of the Android
     * Activities; Start is the iPhone one, because iOS reads NFC only in its own sheet.
     */
    override fun screenItems(plugin: Libre3NativePlugin): List<PreferenceItem> = listOf(
        Libre3IntentKey.Status.withCompose(
            ComposeScreenContent { onBack ->
                val store = remember { slotStore(null) }
                Libre3IosStatusScreen(
                    plugin = plugin,
                    store = store,
                    startScreen = { back -> StartScreen(plugin, back) },
                    formatGlucose = { mgdl -> profileUtil().fromMgdlToStringWithUnits(mgdl) },
                    formatTime = { epochMs -> dateUtil().timeString(epochMs) },
                    formatAge = { millis -> formatSensorAge(millis, rh()) },
                    promotionThrewText = { promotionThrewText(store) },
                    onBack = onBack,
                )
            },
        ),
        Libre3IntentKey.Start.withCompose(
            ComposeScreenContent { onBack -> StartScreen(plugin, onBack) },
        ),
        Libre3IntentKey.Warmup.withCompose(
            ComposeScreenContent { onBack ->
                Libre3WarmupScreen(
                    onBack = onBack,
                    onOpenLog = null,
                    formatTime = { epochMs -> dateUtil().timeString(epochMs) },
                )
            },
        ),
    )

    internal companion object {

        /** The card for warm-up and connection messages. */
        val WARMUP_NOTICE_ID = NotificationId.LIBRE3_IOS_WARMUP

        /** The card for [alert]. */
        val ALERT_NOTICE_ID = NotificationId.LIBRE3_IOS_ALERT

        /** The card for the pre-soak sensor's warm-up, so it never replaces the production one. */
        val PRESOAK_NOTICE_ID = NotificationId.LIBRE3_IOS_PRESOAK_WARMUP
    }
}
