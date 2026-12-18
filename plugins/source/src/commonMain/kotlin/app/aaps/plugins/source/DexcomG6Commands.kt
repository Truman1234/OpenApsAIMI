package app.aaps.plugins.source

import app.aaps.plugins.dexcomg6.G6CommandAnswer
import app.aaps.plugins.dexcomg6.G6CommandKind
import app.aaps.plugins.dexcomg6.G6SensorCode
import app.aaps.plugins.dexcomg6.G6StatusSnapshot

/**
 * What the start, stop, and calibration buttons of the G6 screen may do now.
 *
 * A command is not sent at once. It waits for the next link with the transmitter, which comes
 * about every five minutes. [pending] says which commands still wait.
 */
data class DexcomG6CommandUi(
    /** False when the plugin is off, the id is missing, or listen-only is on. Then no button is shown. */
    val available: Boolean = false,
    /** False before the first link told the phone the transmitter clock. Buttons are shown but off. */
    val clockKnown: Boolean = false,
    val pending: Set<G6CommandKind> = emptySet(),
    val canStart: Boolean = false,
    val canStop: Boolean = false,
    val canCalibrate: Boolean = false,
    /** The answer to the last command this app sent, kept until the plugin stops. */
    val lastAnswer: G6CommandAnswer? = null,
)

/** Pure rules for the G6 command buttons. */
object DexcomG6Commands {

    /**
     * The sensor code from what the person typed. Empty or "0000" is a start without a code
     * ([G6SensorCode.NONE]): that sensor then needs two fingerstick calibrations after warm-up.
     * Null when the text is not one of the printed factory codes.
     */
    fun parseCode(text: String): G6SensorCode? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return G6SensorCode.NONE
        if (trimmed.length != 4 || trimmed.any { !it.isDigit() }) return null
        return G6SensorCode.parse(trimmed)
    }

    /**
     * The answer to show, after [snapshot] came in.
     *
     * Some G6 transmitters answer a start with `TRANSMITTER_END_OF_LIFE` and still start the
     * session (see `G6SessionMachine`). So the start answer is not the last word: when a later
     * link reads a running session, a refused start is shown as accepted, with its code kept.
     * A later link is one whose snapshot has a transmitter time and no command answer of its own.
     */
    fun confirmedAnswer(lastAnswer: G6CommandAnswer?, snapshot: G6StatusSnapshot): G6CommandAnswer? {
        if (lastAnswer == null || lastAnswer.kind != G6CommandKind.START || lastAnswer.accepted) return lastAnswer
        val laterLink = snapshot.lastCommand == null && snapshot.transmitterTimeDexSeconds != null
        return if (laterLink && snapshot.hasSensorSession) lastAnswer.copy(accepted = true) else lastAnswer
    }

    /**
     * A start is offered when no session runs, or when a stop is already waiting (a sensor
     * change: the stop goes out first, then the start, on the same link).
     * A stop is offered while a session runs. A calibration only after warm-up.
     *
     * [answeredOnThisLink] is an answer that came on the link [sessionUp] was read from. That
     * link read the session before the command, so an accepted start or stop is not yet in
     * [sessionUp]; the same button stays off until the next link reads the session again.
     */
    fun ui(
        available: Boolean,
        clockKnown: Boolean,
        sessionUp: Boolean,
        inWarmup: Boolean,
        pending: Set<G6CommandKind>,
        lastAnswer: G6CommandAnswer?,
        answeredOnThisLink: G6CommandAnswer? = null,
    ): DexcomG6CommandUi {
        if (!available) return DexcomG6CommandUi(lastAnswer = lastAnswer)
        val stopWaiting = G6CommandKind.STOP in pending
        val justStarted = answeredOnThisLink?.kind == G6CommandKind.START && answeredOnThisLink.accepted
        val justStopped = answeredOnThisLink?.kind == G6CommandKind.STOP && answeredOnThisLink.accepted
        return DexcomG6CommandUi(
            available = true,
            clockKnown = clockKnown,
            pending = pending,
            canStart = clockKnown && !justStarted && G6CommandKind.START !in pending && (!sessionUp || stopWaiting || justStopped),
            canStop = clockKnown && sessionUp && !justStopped && !stopWaiting,
            canCalibrate = clockKnown && sessionUp && !inWarmup && !justStopped && !stopWaiting,
            lastAnswer = lastAnswer,
        )
    }
}
