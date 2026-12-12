package app.aaps.ui.compose.overview

import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.configuration.Config
import app.aaps.core.interfaces.configuration.InitProgress
import app.aaps.core.interfaces.db.PersistenceLayer
import app.aaps.core.interfaces.db.ProcessedTbrEbData
import app.aaps.core.interfaces.iob.GlucoseStatusProvider
import app.aaps.core.interfaces.iob.IobCobCalculator
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.nsclient.ProcessedDeviceStatusData
import app.aaps.core.interfaces.overview.graph.GraphConfig
import app.aaps.core.interfaces.overview.graph.GraphConfigRepository
import app.aaps.core.interfaces.overview.graph.TimeRange
import app.aaps.core.interfaces.plugin.ActivePlugin
import app.aaps.core.interfaces.profile.ProfileFunction
import app.aaps.core.interfaces.profile.ProfileUtil
import app.aaps.core.interfaces.resources.TextResolver
import app.aaps.core.interfaces.rx.bus.RxBus
import app.aaps.core.interfaces.ui.UiRestartImpl
import app.aaps.core.interfaces.utils.DateUtil
import app.aaps.core.interfaces.utils.DecimalFormatter
import app.aaps.core.interfaces.utils.Translator
import app.aaps.core.interfaces.utils.TrendCalculator
import app.aaps.core.interfaces.utils.fabric.FabricPrivacy
import app.aaps.core.interfaces.workflow.CalculationSignals
import app.aaps.core.keys.interfaces.Preferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * The graph rebuilders read the active pump, and the plugins are only there when the app has started.
 *
 * This cache can be built earlier, for example while the monthly database VACUUM runs. A rebuild then
 * threw `UninitializedPropertyAccessException` from `PluginStore` and the app closed on start. So the
 * rebuilders must wait for the end of the start.
 *
 * runBlocking, not runTest: the cache works on the real IO dispatcher, which virtual time cannot reach.
 */
internal class OverviewDataCacheStartupTest {

    private val initProgress = MutableStateFlow(InitProgress(step = "Optimizing database"))
    private val activePlugin: ActivePlugin = mock()

    private fun buildCache(): OverviewDataCacheImpl {
        val config: Config = mock()
        whenever(config.initProgressFlow).thenReturn(initProgress)
        val dateUtil: DateUtil = mock()
        whenever(dateUtil.now()).thenReturn(NOW)
        val graphConfigRepository: GraphConfigRepository = mock()
        whenever(graphConfigRepository.graphConfigFlow).thenReturn(MutableStateFlow(GraphConfig()))
        val signals: CalculationSignals = mock()
        whenever(signals.progress).thenReturn(MutableStateFlow(100))
        val iobCobCalculator: IobCobCalculator = mock()
        return OverviewDataCacheImpl(
            aapsLogger = mock<AAPSLogger>(),
            persistenceLayer = mock<PersistenceLayer>(),
            processedTbrEbData = mock<ProcessedTbrEbData>(),
            profileUtil = mock<ProfileUtil>(),
            profileFunction = mock<ProfileFunction>(),
            preferences = mock<Preferences>(),
            graphConfigRepository = graphConfigRepository,
            dateUtil = dateUtil,
            trendCalculator = mock<TrendCalculator>(),
            iobCobCalculatorProvider = { iobCobCalculator },
            glucoseStatusProvider = mock<GlucoseStatusProvider>(),
            loop = mock<Loop>(),
            config = config,
            processedDeviceStatusData = mock<ProcessedDeviceStatusData>(),
            rxBus = mock<RxBus>(),
            activePlugin = activePlugin,
            decimalFormatter = mock<DecimalFormatter>(),
            translator = mock<Translator>(),
            rh = mock<TextResolver>(),
            uiRestart = UiRestartImpl(),
            fabricPrivacy = mock<FabricPrivacy>(),
            signals = signals,
            // History mode: only the time range starts a rebuild, so the test controls every trigger.
            observeDatabase = false
        )
    }

    @Test
    fun `no graph rebuild reads the plugins before the app has started`() = runBlocking<Unit> {
        val sut = buildCache()

        sut.updateTimeRange(TimeRange(fromTime = NOW - HOUR, toTime = NOW, endTime = NOW))
        // Longer than the 300 ms debounce, so a rebuild would have run by now.
        delay(1_000)
        verify(activePlugin, never()).activePump

        initProgress.value = initProgress.value.copy(done = true)
        verify(activePlugin, timeout(5_000).atLeastOnce()).activePump
    }

    private companion object {

        const val NOW = 1_000_000_000L
        const val HOUR = 3_600_000L
    }
}
