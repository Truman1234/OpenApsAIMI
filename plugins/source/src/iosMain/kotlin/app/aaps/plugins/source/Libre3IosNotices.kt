package app.aaps.plugins.source

import app.aaps.core.keys.interfaces.TextRef
import app.aaps.plugins.libre3.Libre3WarmupState

/**
 * Which warm-up states of a Libre 3 the person is told about on iPhone, and when.
 *
 * Android shows every state in one ongoing, silent status-bar notification that is updated in
 * place (`Libre3WarmupNotification`). iPhone has no such thing: every post through the
 * notification manager is a banner and a card. So a message is only posted when it changes:
 *
 * - PAIRING: once per pairing.
 * - WARMING: once, and once more when the end time becomes known.
 * - FAILED: once.
 * - CONNECTING and RECONNECTING change nothing: they are the normal duty cycle, and a warm-up card
 *   that is up stays up through them, as the Android notification keeps its countdown.
 * - READY and IDLE take the card down.
 *
 * The same rule as `DexcomOnePlusIosNotices`. Plain logic with no iOS call in it, so it runs in a
 * test.
 *
 * One instance per sensor slot, each with its own [texts], so a pre-soak message never reads like
 * one about the sensor that feeds the loop.
 */
internal class Libre3IosNotices(private val texts: Texts = Texts.PRODUCTION) {

    /** The words of one slot. [warmingUntil] has one placeholder, the time of day the warm-up ends. */
    data class Texts(val pairing: TextRef, val warming: TextRef, val warmingUntil: TextRef, val failed: TextRef) {

        companion object {

            /** The sensor that feeds the loop. */
            val PRODUCTION = Texts(
                pairing = SourceStrings.libre3_ios_notice_pairing,
                warming = SourceStrings.libre3_ios_notice_warming,
                warmingUntil = SourceStrings.libre3_ios_notice_warming_until,
                failed = SourceStrings.libre3_ios_notice_failed,
            )

            /** The pre-soak sensor, which does not feed the loop. */
            val PRESOAK = Texts(
                pairing = SourceStrings.libre3_ios_notice_presoak_pairing,
                warming = SourceStrings.libre3_ios_notice_presoak_warming,
                warmingUntil = SourceStrings.libre3_ios_notice_presoak_warming_until,
                failed = SourceStrings.libre3_ios_notice_presoak_failed,
            )
        }
    }

    /** What the host should do with the card. */
    sealed interface Decision {

        /** Post (or replace) the card with [text]. Its one placeholder, when it has one, is the time of day of [endsAtMs]. */
        data class Post(val text: TextRef, val endsAtMs: Long? = null) : Decision

        /** Take the card down. */
        data object Dismiss : Decision

        /** Leave the card as it is. */
        data object Keep : Decision
    }

    private enum class Kind { PAIRING, WARMING, WARMING_WITH_END, FAILED }

    private var shown: Kind? = null

    /** @param nowMs wall clock now, used only to turn `remainingMs` into an end time. */
    fun decide(state: Libre3WarmupState, nowMs: Long): Decision = when (state.phase) {
        Libre3WarmupState.Phase.IDLE,
        Libre3WarmupState.Phase.READY        -> {
            reset()
            Decision.Dismiss
        }

        Libre3WarmupState.Phase.PAIRING      ->
            postOnce(Kind.PAIRING, Decision.Post(texts.pairing))

        Libre3WarmupState.Phase.WARMING      -> {
            val endsAtMs = state.endsAtEpochMs ?: state.remainingMs?.let { nowMs + it }
            when {
                endsAtMs != null               ->
                    postOnce(Kind.WARMING_WITH_END, Decision.Post(texts.warmingUntil, endsAtMs))
                // An end time once known is not taken back because one message came without it.
                shown == Kind.WARMING_WITH_END -> Decision.Keep
                else                           ->
                    postOnce(Kind.WARMING, Decision.Post(texts.warming))
            }
        }

        Libre3WarmupState.Phase.CONNECTING,
        Libre3WarmupState.Phase.RECONNECTING -> Decision.Keep

        Libre3WarmupState.Phase.FAILED       ->
            postOnce(Kind.FAILED, Decision.Post(texts.failed))
    }

    /** Forget what was shown, when the host has taken the card down by itself. */
    fun reset() {
        shown = null
    }

    private fun postOnce(kind: Kind, post: Decision.Post): Decision {
        if (shown == kind) return Decision.Keep
        shown = kind
        return post
    }
}
