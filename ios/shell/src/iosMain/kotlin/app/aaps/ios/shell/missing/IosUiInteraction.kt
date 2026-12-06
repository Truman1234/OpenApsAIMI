package app.aaps.ios.shell.missing

import app.aaps.core.data.model.TE
import app.aaps.core.data.ue.Action
import app.aaps.core.data.ue.Sources
import app.aaps.core.data.ue.ValueWithUnit
import app.aaps.core.interfaces.InterfacesStrings
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.notifications.AlarmSound
import app.aaps.core.interfaces.notifications.NotificationId
import app.aaps.core.interfaces.notifications.NotificationLevel
import app.aaps.core.interfaces.notifications.NotificationManager
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.rx.events.EventMobileToWear
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.core.objects.extensions.asAnnouncement
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.reflect.KClass

/**
 * The alarm entry point on iOS.
 *
 * [runAlarm] is an alarm the person has to hear: a bolus that failed to reach the pump, for
 * example. Like Android it first stores the alarm as an announcement, so it is in the history with
 * its real time even if nobody opens it. Then it posts an [NotificationLevel.URGENT] notification
 * through the shared [NotificationManager] with the alarm sound, and sets [shownAlarm].
 *
 * [shownAlarm] is what the full screen alarm in `AapsAppHost` shows - the same `ErrorScreen` as
 * Android's `ErrorActivity`, drawn over the whole app. On Android the activity owns its sound
 * (`OWNER_FULLSCREEN`). Here the sound stays with the registry (`OWNER_INTERNAL`), because the iOS
 * `cancelAll()` cannot stop the other owner (see `_docs/ios_blockers.md`). So [stopAlarm] -
 * `muteAllAlarms` - stops it with the same code that stops every other alarm, and the screen only
 * asks for that. When the app is in the background, the notification and its sound are what the
 * person gets; the screen is there when the app comes back.
 *
 * The watch gets the alarm with "Mute 5 min" ([EventData.AlarmRinging] with `canMute = true`), as on
 * Android, and its answers come back as [dismissAlarm] and [muteAlarm].
 *
 * [mainActivity] and [errorHelperActivity] have no iOS meaning at all. They exist so Android code
 * can build an `Intent`, and every reader of them is androidMain - checked, not assumed. They
 * answer with this class so the type is satisfied; reading either on iOS is a bug in the caller,
 * not a value to rely on.
 */
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
@Inject
class IosUiInteraction(
    private val aapsLogger: AAPSLogger,
    // Providers: the registry builds the notification platform, which would be a cycle back to here,
    // and the database is only needed when an alarm fires.
    private val notificationManager: () -> NotificationManager,
    private val persistenceLayer: () -> PersistenceLayer,
    private val config: Config,
    private val rh: TextResolver,
    private val rxBus: RxBus,
    private val appScope: CoroutineScope
) : UiInteraction {

    /** One alarm on the full screen alarm. A newer alarm takes the place of the older one, as on Android. */
    data class ShownAlarm(val title: String, val status: String, val sound: AlarmSound?)

    private val _shownAlarm = MutableStateFlow<ShownAlarm?>(null)

    /** The alarm the full screen alarm shows now, or null when it is closed. */
    val shownAlarm: StateFlow<ShownAlarm?> = _shownAlarm.asStateFlow()

    /** The alarm that rings again after a mute, until it rang or a stop or a new alarm ended it. */
    private var reRing: Job? = null

    override val mainActivity: KClass<*> get() = IosUiInteraction::class
    override val errorHelperActivity: KClass<*> get() = IosUiInteraction::class

    override fun runAlarm(status: String, title: String, sound: AlarmSound?) = runAlarm(status, title, sound, announce = true)

    /** [announce] is false for the second ring after a mute: the announcement was written the first time. */
    private fun runAlarm(status: String, title: String, sound: AlarmSound?, announce: Boolean) {
        // A new alarm takes the place of a muted one
        reRing?.cancel()
        reRing = null
        if (config.APS && announce)
            appScope.launch {
                persistenceLayer().insertPumpTherapyEventIfNewByTimestamp(
                    therapyEvent = TE.asAnnouncement(status),
                    action = Action.CAREPORTAL,
                    source = Sources.Aaps,
                    note = status,
                    listValues = listOf(ValueWithUnit.TEType(TE.Type.ANNOUNCEMENT))
                )
            }
        aapsLogger.debug(LTag.CORE, "runAlarm: $title - $status (sound=$sound)")
        _shownAlarm.value = ShownAlarm(title = title, status = status, sound = sound)
        notificationManager().post(
            id = NotificationId.TOAST_ALARM,
            text = rh.gs(InterfacesStrings.confirmation_line, title, status),
            level = NotificationLevel.URGENT,
            validMinutes = 0,
            // The same default as Android's AlarmNotificationManager when no sound is given.
            sound = sound ?: AlarmSound.ERROR
        )
        // After the post: the registry tells the watch about the URGENT notification too, without
        // "Mute 5 min". The newest message wins on the watch, so this one has to come last.
        rxBus.send(EventMobileToWear(EventData.AlarmRinging(now(), title = title, status = status, canMute = true)))
    }

    /**
     * Clears the registry's alarms, stops the audio it owns, and cancels the notifications.
     *
     * The full screen alarm stays open, as Android's does after "Silence": it closes with
     * [dismissAlarm] or its own "Silence and close". The registry tells the watch that the alarm stopped.
     */
    override fun stopAlarm(reason: String) {
        aapsLogger.debug(LTag.CORE, "stopAlarm: $reason")
        // A muted alarm that is stopped does not come back
        reRing?.cancel()
        reRing = null
        notificationManager().muteAllAlarms()
    }

    /** [stopAlarm], and the full screen alarm closes. Also used by the watch's "Silence". */
    override fun dismissAlarm(reason: String) {
        stopAlarm(reason)
        _shownAlarm.value = null
    }

    /**
     * [stopAlarm] now, and the same alarm rings again after [minutes], unless it was stopped or a
     * new alarm came in between. The full screen alarm stays open.
     */
    override fun muteAlarm(minutes: Int, reason: String) {
        stopAlarm(reason)
        val alarm = _shownAlarm.value ?: return
        reRing = appScope.launch {
            delay(minutes.minutes)
            reRing = null
            aapsLogger.debug(LTag.CORE, "Alarm rings again after $minutes min: ${alarm.title} - ${alarm.status}")
            runAlarm(alarm.status, alarm.title, alarm.sound, announce = false)
        }
    }

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()
}
