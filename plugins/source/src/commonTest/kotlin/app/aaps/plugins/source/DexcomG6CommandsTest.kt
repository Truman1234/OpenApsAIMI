package app.aaps.plugins.source

import app.aaps.plugins.dexcomg6.G6CommandAnswer
import app.aaps.plugins.dexcomg6.G6CommandKind
import app.aaps.plugins.dexcomg6.G6SensorCode
import app.aaps.plugins.dexcomg6.G6SessionPhase
import app.aaps.plugins.dexcomg6.G6StatusSnapshot
import app.aaps.plugins.dexcomg6.G6TransmitterModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DexcomG6CommandsTest {

    @Test
    fun anEmptyCodeIsACodelessStartAndOnlyFactoryCodesAreTaken() {
        assertEquals(G6SensorCode.NONE, DexcomG6Commands.parseCode(""))
        assertEquals(G6SensorCode.NONE, DexcomG6Commands.parseCode("  "))
        assertEquals(G6SensorCode.NONE, DexcomG6Commands.parseCode("0000"))
        assertEquals("9713", DexcomG6Commands.parseCode(" 9713 ")?.code)
        assertTrue(DexcomG6Commands.parseCode("9713")!!.carriesParameters)
        assertNull(DexcomG6Commands.parseCode("1234"))
        assertNull(DexcomG6Commands.parseCode("971"))
        assertNull(DexcomG6Commands.parseCode("97a3"))
    }

    @Test
    fun withoutASessionOnlyStartIsOffered() {
        val ui = ui(sessionUp = false)
        assertTrue(ui.canStart)
        assertFalse(ui.canStop)
        assertFalse(ui.canCalibrate)
    }

    @Test
    fun aRunningSessionOffersStopAndCalibrationAfterWarmup() {
        val running = ui(sessionUp = true)
        assertFalse(running.canStart)
        assertTrue(running.canStop)
        assertTrue(running.canCalibrate)
        assertFalse(ui(sessionUp = true, inWarmup = true).canCalibrate)
    }

    @Test
    fun aWaitingStopAllowsTheStartOfTheNextSensor() {
        val changing = ui(sessionUp = true, pending = setOf(G6CommandKind.STOP))
        assertTrue(changing.canStart)
        assertFalse(changing.canStop)
        assertFalse(changing.canCalibrate)
        assertFalse(ui(sessionUp = false, pending = setOf(G6CommandKind.START)).canStart)
    }

    @Test
    fun anAnswerOnTheSameLinkKeepsThatButtonOffUntilTheNextLink() {
        val started = G6CommandAnswer(G6CommandKind.START, accepted = true, answer = "STARTED")
        assertFalse(ui(sessionUp = false, answeredOnThisLink = started).canStart)
        val stopped = G6CommandAnswer(G6CommandKind.STOP, accepted = true, answer = "STOPPED")
        val afterStop = ui(sessionUp = true, answeredOnThisLink = stopped)
        assertFalse(afterStop.canStop)
        assertFalse(afterStop.canCalibrate)
        assertTrue(afterStop.canStart)
        val refused = G6CommandAnswer(G6CommandKind.START, accepted = false, answer = "STALE_START")
        assertTrue(ui(sessionUp = false, answeredOnThisLink = refused).canStart)
    }

    @Test
    fun aStartAnsweredEndOfLifeIsAcceptedWhenTheNextLinkReadsASession() {
        val endOfLife = G6CommandAnswer(G6CommandKind.START, accepted = false, answer = "TRANSMITTER_END_OF_LIFE")
        // The same link: its snapshot carries the answer and the session from before the start.
        val sameLink = snap(hasSession = false, transmitter = 100L).copy(lastCommand = endOfLife)
        assertEquals(endOfLife, DexcomG6Commands.confirmedAnswer(endOfLife, sameLink))
        // A new link that has not read the time yet says nothing.
        assertEquals(endOfLife, DexcomG6Commands.confirmedAnswer(endOfLife, snap(phase = G6SessionPhase.WAITING_FOR_AUTH)))
        // The next link reads no session: the start really did not take.
        assertEquals(endOfLife, DexcomG6Commands.confirmedAnswer(endOfLife, snap(hasSession = false, transmitter = 400L)))
        // The next link reads a running session: the start took, the code stays.
        val confirmed = DexcomG6Commands.confirmedAnswer(endOfLife, snap(hasSession = true, transmitter = 400L))
        assertEquals(endOfLife.copy(accepted = true), confirmed)

        val stop = G6CommandAnswer(G6CommandKind.STOP, accepted = false, answer = "NO_SESSION")
        assertEquals(stop, DexcomG6Commands.confirmedAnswer(stop, snap(hasSession = true, transmitter = 400L)))
        assertNull(DexcomG6Commands.confirmedAnswer(null, snap(hasSession = true, transmitter = 400L)))
    }

    @Test
    fun withoutTheClockOrInListenOnlyNothingCanBeSent() {
        val noClock = ui(sessionUp = true, clockKnown = false)
        assertTrue(noClock.available)
        assertFalse(noClock.canStart || noClock.canStop || noClock.canCalibrate)
        val off = DexcomG6Commands.ui(
            available = false,
            clockKnown = true,
            sessionUp = true,
            inWarmup = false,
            pending = emptySet(),
            lastAnswer = null,
        )
        assertFalse(off.available)
        assertFalse(off.canStart || off.canStop || off.canCalibrate)
    }

    @Test
    fun theScreenFollowsTheLastTimedSnapshotAndHidesCommandsInListenOnly() {
        val timed = snap(hasSession = true, transmitter = 5_000L)
        val linkStarting = snap(phase = G6SessionPhase.WAITING_FOR_AUTH)
        val state = dexcomG6Screen(
            snapshot = linkStarting,
            transmitterId = "8ABCDE",
            running = true,
            clockKnown = true,
            timed = timed,
        )
        assertTrue(state.commands.canStop)
        assertFalse(state.commands.canStart)

        val beforeFirstLink = dexcomG6Screen(snapshot = null, transmitterId = "8ABCDE", running = true, clockKnown = true)
        assertTrue(beforeFirstLink.commands.available)
        assertFalse(beforeFirstLink.commands.canStart)

        val listening = dexcomG6Screen(
            snapshot = timed,
            transmitterId = "8ABCDE",
            running = true,
            listenOnly = true,
            clockKnown = true,
            timed = timed,
        )
        assertFalse(listening.commands.available)

        val noId = dexcomG6Screen(snapshot = timed, transmitterId = "", running = true, clockKnown = true, timed = timed)
        assertFalse(noId.commands.available)
    }

    private fun ui(
        sessionUp: Boolean,
        inWarmup: Boolean = false,
        clockKnown: Boolean = true,
        pending: Set<G6CommandKind> = emptySet(),
        answeredOnThisLink: G6CommandAnswer? = null,
    ) = DexcomG6Commands.ui(
        available = true,
        clockKnown = clockKnown,
        sessionUp = sessionUp,
        inWarmup = inWarmup,
        pending = pending,
        lastAnswer = null,
        answeredOnThisLink = answeredOnThisLink,
    )

    private fun snap(
        phase: G6SessionPhase = G6SessionPhase.READING,
        hasSession: Boolean = false,
        transmitter: Long? = null,
    ) = G6StatusSnapshot(
        phase = phase,
        model = G6TransmitterModel.G6,
        transmitterId = "8ABCDE",
        slot = 2,
        hasSensorSession = hasSession,
        transmitterTimeDexSeconds = transmitter,
    )
}
