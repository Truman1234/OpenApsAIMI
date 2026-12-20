package app.aaps.pump.danars.services

import app.aaps.core.data.pump.defs.PumpDescription
import app.aaps.core.interfaces.pump.DetailedBolusInfo
import app.aaps.core.interfaces.pump.DetailedBolusInfoStorage
import app.aaps.core.interfaces.pump.PumpInsulin
import app.aaps.pump.dana.DanaStrings
import app.aaps.pump.dana.keys.DanaIntKey
import app.aaps.pump.danars.DanaRSTestBase
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mock
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * The bolus decisions that Android and iOS share. A fake driver stands for the pump: it records the
 * bolus and reports how much was given, as the progress packets of the pump do.
 */
class DanaRsBolusLogicTest : DanaRSTestBase() {

    @Mock lateinit var detailedBolusInfoStorage: DetailedBolusInfoStorage

    private val boluses = mutableListOf<Double>()
    private var stops = 0

    /** What the pump reports as given, and whether the connection held */
    private var delivered = 0.0
    private var connectionOk = true

    private val driver = object : DanaRsBolusDriver {
        override suspend fun bolus(detailedBolusInfo: DetailedBolusInfo): Boolean {
            boluses += detailedBolusInfo.insulin
            bolusProgressData.start(detailedBolusInfo.insulin, isSMB = false)
            bolusProgressData.updateProgress(PumpInsulin(delivered))
            return connectionOk
        }

        override suspend fun bolusStop() {
            stops++
        }
    }

    private lateinit var logic: DanaRsBolusLogic

    private fun logic(driver: DanaRsBolusDriver?) = DanaRsBolusLogic(
        aapsLogger = aapsLogger,
        rh = rh,
        dateUtil = dateUtil,
        preferences = preferences,
        danaPump = danaPump,
        detailedBolusInfoStorage = detailedBolusInfoStorage,
        bolusProgressData = bolusProgressData,
        pumpEnactResultProvider = pumpEnactResultProvider,
        pumpDescription = { PumpDescription().also { it.bolusStep = 0.1 } },
        driver = { driver }
    )

    @BeforeEach
    fun setUpLogic() {
        whenever(preferences.get(DanaIntKey.BolusSpeed)).thenReturn(0)
        // doReturn: whenever() would call the stubbed gs() first, and that throws for an unknown text
        doReturn("bolus error").whenever(rh).gs(eq(DanaStrings.boluserrorcode), anyOrNull(), anyOrNull(), anyOrNull())
        logic = logic(driver)
    }

    @Test
    fun aDeliveredBolusIsASuccess() = runBlocking<Unit> {
        delivered = 1.0

        val result = logic.deliverTreatment(DetailedBolusInfo().apply { insulin = 1.0 })

        assertThat(boluses).containsExactly(1.0)
        assertThat(result.success).isTrue()
        assertThat(result.enacted).isTrue()
        assertThat(result.bolusDelivered).isWithin(0.0001).of(1.0)
    }

    @Test
    fun theStoredBolusInfoHasTheEstimatedEnd() = runBlocking<Unit> {
        // The pump writes the BOLUS record at the end of the bolus: 2 U at 12 s/U end 24 s after now
        delivered = 2.0
        val info = DetailedBolusInfo().apply { insulin = 2.0 }

        logic.deliverTreatment(info)

        assertThat(info.timestamp).isEqualTo(dateUtil.now() + 24_000L)
        verify(detailedBolusInfoStorage).add(info)
    }

    @Test
    fun aBrokenConnectionFails() = runBlocking<Unit> {
        delivered = 0.4
        connectionOk = false

        val result = logic.deliverTreatment(DetailedBolusInfo().apply { insulin = 1.0 })

        assertThat(result.success).isFalse()
        assertThat(result.enacted).isFalse()
        assertThat(result.bolusDelivered).isWithin(0.0001).of(0.4)
    }

    @Test
    fun lessThanAskedFails() = runBlocking<Unit> {
        delivered = 0.5

        val result = logic.deliverTreatment(DetailedBolusInfo().apply { insulin = 1.0 })

        assertThat(result.success).isFalse()
    }

    @Test
    fun aStoppedBolusIsASuccessWithWhatWasGiven() = runBlocking<Unit> {
        delivered = 0.3
        danaPump.bolusStopped = true

        val result = logic.deliverTreatment(DetailedBolusInfo().apply { insulin = 1.0 })

        assertThat(result.success).isTrue()
        assertThat(result.enacted).isTrue()
        assertThat(result.bolusDelivered).isWithin(0.0001).of(0.3)
    }

    @Test
    fun noConnectionGivesNoBolus() = runBlocking<Unit> {
        val result = logic(null).deliverTreatment(DetailedBolusInfo().apply { insulin = 1.0 })

        assertThat(boluses).isEmpty()
        assertThat(result.success).isFalse()
    }

    @Test
    fun stopGoesToTheDriver() = runBlocking<Unit> {
        logic.stopBolusDelivering()

        assertThat(stops).isEqualTo(1)
    }

    @Test
    fun anUnknownDanaI2ErrorShowsTheFlagsInHex() {
        danaPump.hwModel = 0x0B

        assertThat(logic.bolusStartErrorText(0x0800)).isEqualTo("0x0800")
    }

    @Test
    fun anUnknownOldPumpErrorShowsTheNumber() {
        danaPump.hwModel = 0x05

        assertThat(logic.bolusStartErrorText(0x05)).isEqualTo("5")
    }
}
