package app.aaps.plugins.source

import android.content.Context
import android.content.Intent
import app.aaps.core.interfaces.source.SensorSlot
import app.aaps.core.keys.interfaces.PreferenceItem
import app.aaps.core.keys.interfaces.withClick
import app.aaps.plugins.libre3.Libre3CgmDriver
import app.aaps.plugins.libre3.Libre3WarmupState
import app.aaps.plugins.libre3.identity.Libre3SensorStore
import app.aaps.plugins.libre3.setContext
import app.aaps.plugins.source.activities.Libre3StartActivity
import app.aaps.plugins.source.activities.Libre3StatusActivity
import app.aaps.plugins.source.activities.Libre3WarmupActivity
import app.aaps.plugins.source.keys.Libre3IntentKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.binding

/**
 * [Libre3Host] on Android: the shared preferences files and the GATT stack of a `Context`, the
 * `connectedDevice` foreground service, the status-bar warm-up message and the three Activities.
 *
 * Every answer here is the call the plugin made itself before it became shared code, so Android
 * behaves exactly as it did.
 */
@ContributesBinding(AppScope::class, binding = binding<Libre3Host>())
@SingleIn(AppScope::class)
@Inject
class Libre3AndroidHost(private val context: Context) : Libre3Host {

    /** The status bar message, so the user can leave the warm-up screen and still see progress. */
    private val warmupNotification by lazy { Libre3WarmupNotification(context) }

    /**
     * The same message for the pre-soak slot, with its own id and its own title.
     *
     * `by lazy`, so without a pre-soak no second channel registration is made until it is needed.
     */
    private val stagingWarmupNotification by lazy { Libre3WarmupNotification(context, SensorSlot.STAGING) }

    private fun notification(slot: SensorSlot): Libre3WarmupNotification =
        if (slot == SensorSlot.STAGING) stagingWarmupNotification else warmupNotification

    override fun attachPlatform(driver: Libre3CgmDriver) = driver.setContext(context)

    override fun slotStore(namespace: String?): Libre3SensorStore = Libre3SensorStore(context, namespace)

    override fun setSessionServiceWanted(wanted: Boolean): Throwable? =
        if (wanted) {
            Libre3SessionService.start(context.applicationContext)
        } else {
            Libre3SessionService.stop(context.applicationContext)
            null
        }

    override fun showWarmup(slot: SensorSlot, state: Libre3WarmupState) = notification(slot).update(state)

    override fun cancelWarmup(slot: SensorSlot) = notification(slot).cancel()

    override fun alert(message: String) = warmupNotification.alert(message)

    override fun screenItems(plugin: Libre3NativePlugin): List<PreferenceItem> = listOf(
        Libre3IntentKey.Status.withClick { open(Libre3StatusActivity::class.java) },
        Libre3IntentKey.Start.withClick { open(Libre3StartActivity::class.java) },
        Libre3IntentKey.Warmup.withClick { open(Libre3WarmupActivity::class.java) },
    )

    private fun open(activity: Class<*>) {
        context.startActivity(Intent(context, activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
