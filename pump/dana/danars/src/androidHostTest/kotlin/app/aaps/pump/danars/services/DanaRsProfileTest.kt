package app.aaps.pump.danars.services

import app.aaps.core.data.pump.defs.PumpDescription
import app.aaps.core.interfaces.profile.Profile
import app.aaps.core.interfaces.pump.PumpProfile
import app.aaps.pump.dana.DanaStrings
import app.aaps.pump.danars.DanaRSTestBase
import app.aaps.pump.danars.comm.DanaRSPacket
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetProfileBasalRate
import app.aaps.pump.danars.comm.DanaRSPacketBasalSetProfileNumber
import app.aaps.pump.danars.comm.DanaRSPacketBolusSet24CIRCFArray
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mock
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * The profile writing that Android and iOS share. A fake link stands for the pump: it answers each
 * packet with OK or with an error, or gives no answer.
 */
class DanaRsProfileTest : DanaRSTestBase() {

    @Mock lateinit var statusReader: DanaRsStatusReader
    @Mock lateinit var profile: Profile

    /** What the pump answers, by packet class. Missing: no answer. */
    private val answers = mutableMapOf<Class<*>, Int>()
    private val sent = mutableListOf<String>()

    private val link = object : DanaRsLink {
        override val isConnected: Boolean get() = true

        override suspend fun sendMessage(message: DanaRSPacket) {
            sent += message::class.java.simpleName
            val answer = answers[message::class.java] ?: return
            message.handleMessage(byteArrayOf(0, 0, answer.toByte()))
            message.setReceived()
        }

        override suspend fun disconnect(reason: String) = Unit
    }

    private lateinit var commands: DanaRsProfileCommands

    @BeforeEach
    fun setUpCommands() {
        for (hour in 0..23) whenever(profile.getBasalTimeFromMidnight(hour * 3600)).thenReturn(1.0)
        // doReturn: whenever() would call the stubbed gs() first, and that throws for an unknown text
        doReturn("Updating basal rates").whenever(rh).gs(eq(DanaStrings.updatingbasalrates))
        commands = DanaRsProfileCommands(
            aapsLogger = aapsLogger,
            rxBus = rxBus,
            rh = rh,
            danaPump = danaPump,
            link = link,
            statusReader = statusReader,
            packets = DanaRsProfileCommands.Packets(
                basalSetProfileBasalRate = { DanaRSPacketBasalSetProfileBasalRate(aapsLogger) },
                basalSetProfileNumber = { DanaRSPacketBasalSetProfileNumber(aapsLogger) },
                bolusSet24CIRCFArray = { mock<DanaRSPacketBolusSet24CIRCFArray>().also { whenever(it.with(any())).thenReturn(it) } }
            )
        )
    }

    @Test
    fun ratesThePumpTookAreMadeActive() = runBlocking<Unit> {
        answers[DanaRSPacketBasalSetProfileBasalRate::class.java] = 0
        answers[DanaRSPacketBasalSetProfileNumber::class.java] = 0

        val result = commands.updateBasalsInPump(profile)

        assertThat(result).isTrue()
        assertThat(sent).containsExactly("DanaRSPacketBasalSetProfileBasalRate", "DanaRSPacketBasalSetProfileNumber").inOrder()
        verify(statusReader).readPumpStatus()
    }

    @Test
    fun ratesThePumpRefusedAreNotMadeActive() = runBlocking<Unit> {
        answers[DanaRSPacketBasalSetProfileBasalRate::class.java] = 1

        val result = commands.updateBasalsInPump(profile)

        assertThat(result).isFalse()
        assertThat(sent).containsExactly("DanaRSPacketBasalSetProfileBasalRate")
        // The state is read again also after a failed write
        verify(statusReader).readPumpStatus()
    }

    @Test
    fun noAnswerIsNotASuccess() = runBlocking<Unit> {
        val result = commands.updateBasalsInPump(profile)

        assertThat(result).isFalse()
        assertThat(sent).containsExactly("DanaRSPacketBasalSetProfileBasalRate")
    }

    @Test
    fun aRefusedActivationFails() = runBlocking<Unit> {
        answers[DanaRSPacketBasalSetProfileBasalRate::class.java] = 0
        answers[DanaRSPacketBasalSetProfileNumber::class.java] = 1

        assertThat(commands.updateBasalsInPump(profile)).isFalse()
    }

    // The profile decisions

    private var initialized = true
    private var updateResult = true
    private var statusReads = 0
    private var writes = 0

    private val driver = object : DanaRsProfileDriver {
        override suspend fun readPumpStatus() {
            statusReads++
        }

        override suspend fun updateBasalsInPump(profile: Profile): Boolean {
            writes++
            return updateResult
        }
    }

    private fun logic() = DanaRsProfileLogic(
        aapsLogger = aapsLogger,
        rh = rh,
        danaPump = danaPump,
        pumpEnactResultProvider = pumpEnactResultProvider,
        pumpDescription = { PumpDescription().also { it.basalStep = 0.01 } },
        isInitialized = { initialized },
        driver = { driver }
    )

    @Test
    fun aWrittenProfileIsEnacted() = runBlocking<Unit> {
        val result = logic().setNewBasalProfile(mock<PumpProfile>())

        assertThat(writes).isEqualTo(1)
        assertThat(result.success).isTrue()
        assertThat(result.enacted).isTrue()
    }

    @Test
    fun aFailedWriteIsNotASuccess() = runBlocking<Unit> {
        updateResult = false

        val result = logic().setNewBasalProfile(mock<PumpProfile>())

        assertThat(result.success).isFalse()
        assertThat(result.enacted).isFalse()
    }

    @Test
    fun anUnreadPumpIsReadFirstAndNotWritten() = runBlocking<Unit> {
        initialized = false

        val result = logic().setNewBasalProfile(mock<PumpProfile>())

        assertThat(statusReads).isEqualTo(1)
        assertThat(writes).isEqualTo(0)
        assertThat(result.success).isFalse()
        assertThat(result.cancelled).isTrue()
    }

    @Test
    fun theProfileIsSetWhenAllHoursMatch() {
        danaPump.activeProfile = 0
        danaPump.pumpProfiles = arrayOf(Array(48) { 1.0 })
        val pumpProfile = mock<PumpProfile>()
        for (hour in 0..23) whenever(pumpProfile.getBasalTimeFromMidnight(hour * 3600)).thenReturn(1.0)

        assertThat(logic().isThisProfileSet(pumpProfile)).isTrue()
    }

    @Test
    fun oneDifferentHourMeansNotSet() {
        danaPump.activeProfile = 0
        danaPump.pumpProfiles = arrayOf(Array(48) { 1.0 })
        val pumpProfile = mock<PumpProfile>()
        for (hour in 0..23) whenever(pumpProfile.getBasalTimeFromMidnight(hour * 3600)).thenReturn(if (hour == 5) 1.2 else 1.0)

        assertThat(logic().isThisProfileSet(pumpProfile)).isFalse()
    }

    @Test
    fun writeIsNotTriedWithoutConnection() = runBlocking<Unit> {
        val noDriver = DanaRsProfileLogic(
            aapsLogger = aapsLogger,
            rh = rh,
            danaPump = danaPump,
            pumpEnactResultProvider = pumpEnactResultProvider,
            pumpDescription = { PumpDescription() },
            isInitialized = { true },
            driver = { null }
        )

        assertThat(noDriver.setNewBasalProfile(mock<PumpProfile>()).success).isFalse()
        verify(statusReader, never()).readPumpStatus()
    }
}
