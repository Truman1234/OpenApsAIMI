package app.aaps.pump.danars.services

import app.aaps.core.data.pump.defs.PumpDescription
import app.aaps.core.data.time.T
import app.aaps.core.interfaces.pump.PumpSync
import app.aaps.core.interfaces.pump.TemporaryBasalStorage
import app.aaps.pump.danars.DanaRSTestBase
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock

/**
 * The temp basal decisions that Android and iOS share. A fake driver stands for the pump: it records
 * each command and starts or ends the temp basal in [DanaPump][app.aaps.pump.dana.DanaPump] as the
 * history reading would.
 */
class DanaRsTempBasalLogicTest : DanaRSTestBase() {

    @Mock lateinit var temporaryBasalStorage: TemporaryBasalStorage

    private val commands = mutableListOf<String>()

    /** False makes every command fail, as a lost connection would */
    private var pumpAnswers = true

    private val driver = object : DanaRsTempBasalDriver {
        override suspend fun tempBasal(percent: Int, durationInHours: Int): Boolean =
            start("tempBasal $percent ${durationInHours}h", percent, T.hours(durationInHours.toLong()).msecs())

        override suspend fun highTempBasal(percent: Int): Boolean =
            start("highTempBasal $percent", percent, T.mins(if (percent > 100) 15L else 30L).msecs())

        override suspend fun tempBasalShortDuration(percent: Int, durationInMinutes: Int): Boolean =
            start("tempBasalShortDuration $percent ${durationInMinutes}min", percent, T.mins(durationInMinutes.toLong()).msecs())

        override suspend fun tempBasalStop(): Boolean {
            commands += "tempBasalStop"
            if (pumpAnswers) danaPump.fromTemporaryBasal(null)
            return pumpAnswers
        }

        private fun start(command: String, percent: Int, duration: Long): Boolean {
            commands += command
            if (pumpAnswers) danaPump.fromTemporaryBasal(tbr(percent, duration))
            return pumpAnswers
        }
    }

    private lateinit var logic: DanaRsTempBasalLogic

    private fun tbr(percent: Int, duration: Long) =
        PumpSync.PumpState.TemporaryBasal(dateUtil.now(), duration, percent.toDouble(), false, PumpSync.TemporaryBasalType.NORMAL, 0L, 0L)

    @BeforeEach
    fun setUpLogic() {
        danaPump.currentBasal = 1.0
        logic = DanaRsTempBasalLogic(
            aapsLogger = aapsLogger,
            rh = rh,
            dateUtil = dateUtil,
            danaPump = danaPump,
            temporaryBasalStorage = temporaryBasalStorage,
            pumpEnactResultProvider = pumpEnactResultProvider,
            pumpDescription = { PumpDescription().also { it.maxTempPercent = 500 } },
            baseBasalRate = { danaPump.currentBasal },
            driver = { driver }
        )
    }

    @Test
    fun aHighRateUsesTheApsCommandWithTheRoundedPercent() = runBlocking<Unit> {
        // 1.55 U/h on a 1.0 U/h base is 155 %, rounded down to 150 %
        val result = logic.setTempBasalAbsolute(1.55, 30, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(commands).containsExactly("highTempBasal 150")
        assertThat(result.success).isTrue()
        assertThat(result.enacted).isTrue()
        assertThat(result.percent).isEqualTo(150)
    }

    @Test
    fun aLowRateIsRoundedUp() = runBlocking<Unit> {
        // 0.43 U/h is 43 %, rounded up to the next 10 %: 50 %
        logic.setTempBasalAbsolute(0.43, 30, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(commands).containsExactly("highTempBasal 50")
    }

    @Test
    fun aLongZeroTempUsesTheHourCommand() = runBlocking<Unit> {
        logic.setTempBasalAbsolute(0.0, 120, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(commands).containsExactly("tempBasal 0 2h")
    }

    @Test
    fun theSameTempBasalIsNotSentAgain() = runBlocking<Unit> {
        danaPump.fromTemporaryBasal(tbr(150, T.mins(15).msecs()))

        val result = logic.setTempBasalAbsolute(1.5, 30, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(commands).isEmpty()
        assertThat(result.success).isTrue()
        assertThat(result.enacted).isFalse()
    }

    @Test
    fun theBaseRateCancelsARunningTempBasal() = runBlocking<Unit> {
        danaPump.fromTemporaryBasal(tbr(150, T.mins(15).msecs()))

        val result = logic.setTempBasalAbsolute(1.0, 30, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(commands).containsExactly("tempBasalStop")
        assertThat(result.success).isTrue()
        assertThat(result.isTempCancel).isTrue()
    }

    @Test
    fun aPercentOf30MinutesUsesTheShortCommand() = runBlocking<Unit> {
        logic.setTempBasalPercent(80, 30, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(commands).containsExactly("tempBasalShortDuration 80 30min")
    }

    @Test
    fun aPercentAboveThePumpLimitIsCut() = runBlocking<Unit> {
        logic.setTempBasalPercent(900, 60, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(commands).containsExactly("tempBasal 500 1h")
    }

    @Test
    fun aCommandThePumpDidNotTakeFails() = runBlocking<Unit> {
        pumpAnswers = false

        val result = logic.setTempBasalAbsolute(2.0, 30, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(result.success).isFalse()
        assertThat(result.enacted).isFalse()
    }

    @Test
    fun noConnectionFailsWithoutACommand() = runBlocking<Unit> {
        val noDriver = DanaRsTempBasalLogic(
            aapsLogger = aapsLogger,
            rh = rh,
            dateUtil = dateUtil,
            danaPump = danaPump,
            temporaryBasalStorage = temporaryBasalStorage,
            pumpEnactResultProvider = pumpEnactResultProvider,
            pumpDescription = { PumpDescription() },
            baseBasalRate = { danaPump.currentBasal },
            driver = { null }
        )

        val result = noDriver.setTempBasalPercent(150, 60, enforceNew = false, tbrType = PumpSync.TemporaryBasalType.NORMAL)

        assertThat(result.success).isFalse()
        assertThat(commands).isEmpty()
    }
}
