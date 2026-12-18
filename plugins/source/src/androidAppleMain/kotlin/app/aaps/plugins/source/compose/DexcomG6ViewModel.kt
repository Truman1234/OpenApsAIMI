package app.aaps.plugins.source.compose

import androidx.lifecycle.ViewModel
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.plugins.dexcomg6.G6CommandKind
import app.aaps.plugins.dexcomg6.G6CommandRequest
import app.aaps.plugins.dexcomg6.G6SensorCode
import app.aaps.plugins.source.DexcomG6Host
import app.aaps.plugins.source.DexcomG6Plugin
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlin.math.roundToInt

/**
 * The plugin and the host, for the shared G6 screens. The screen reads them, and queues a
 * sensor start, stop, or calibration through the plugin.
 */
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
@ViewModelKey
@Inject
class DexcomG6ViewModel(
    val plugin: DexcomG6Plugin,
    val host: DexcomG6Host,
    private val profileUtil: ProfileUtil,
) : ViewModel() {

    /** The glucose unit the person uses. The calibration field takes this unit. */
    val units: GlucoseUnit get() = profileUtil.units

    fun startSensor(code: G6SensorCode): G6CommandRequest? = plugin.startSensor(code)

    fun stopSensor(): G6CommandRequest? = plugin.stopSensor()

    /** [value] is in [units]. The transmitter takes whole mg/dL. */
    fun calibrate(value: Double): G6CommandRequest? =
        plugin.calibrate(profileUtil.convertToMgdl(value, units).roundToInt())

    fun cancel(kind: G6CommandKind) = plugin.cancelCommand(kind)
}
