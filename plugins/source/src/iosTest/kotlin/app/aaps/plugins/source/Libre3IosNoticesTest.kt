package app.aaps.plugins.source

import app.aaps.plugins.libre3.Libre3WarmupState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Which Libre 3 warm-up states reach the person on iPhone, and how often.
 *
 * Every post on iPhone is a banner, so the rule under test is "post when the message changes".
 * No test name here may contain a comma: these run on Kotlin/Native.
 */
class Libre3IosNoticesTest {

    private val notices = Libre3IosNotices()
    private val now = 1_000_000L

    private fun decide(phase: Libre3WarmupState.Phase, remainingMs: Long? = null, endsAtEpochMs: Long? = null) =
        notices.decide(Libre3WarmupState(phase = phase, remainingMs = remainingMs, endsAtEpochMs = endsAtEpochMs), now)

    @Test
    fun pairingIsToldOnce() {
        val first = decide(Libre3WarmupState.Phase.PAIRING)
        val second = decide(Libre3WarmupState.Phase.PAIRING)

        assertEquals(SourceStrings.libre3_ios_notice_pairing, assertIs<Libre3IosNotices.Decision.Post>(first).text)
        assertEquals(Libre3IosNotices.Decision.Keep, second)
    }

    @Test
    fun connectingAndReconnectingPostNothing() {
        assertEquals(Libre3IosNotices.Decision.Keep, decide(Libre3WarmupState.Phase.CONNECTING))
        assertEquals(Libre3IosNotices.Decision.Keep, decide(Libre3WarmupState.Phase.RECONNECTING))
    }

    @Test
    fun warmingIsToldAgainOnceTheEndTimeIsKnown() {
        val first = decide(Libre3WarmupState.Phase.WARMING)
        val withEnd = decide(Libre3WarmupState.Phase.WARMING, remainingMs = 60_000L)
        val again = decide(Libre3WarmupState.Phase.WARMING, remainingMs = 59_000L)
        val withoutEnd = decide(Libre3WarmupState.Phase.WARMING)

        assertEquals(SourceStrings.libre3_ios_notice_warming, assertIs<Libre3IosNotices.Decision.Post>(first).text)
        val post = assertIs<Libre3IosNotices.Decision.Post>(withEnd)
        assertEquals(SourceStrings.libre3_ios_notice_warming_until, post.text)
        assertEquals(now + 60_000L, post.endsAtMs)
        assertEquals(Libre3IosNotices.Decision.Keep, again)
        assertEquals(Libre3IosNotices.Decision.Keep, withoutEnd)
    }

    @Test
    fun readyTakesTheCardDownAndAFailureIsToldAgainAfterIt() {
        assertIs<Libre3IosNotices.Decision.Post>(decide(Libre3WarmupState.Phase.FAILED))
        assertEquals(Libre3IosNotices.Decision.Keep, decide(Libre3WarmupState.Phase.FAILED))
        assertEquals(Libre3IosNotices.Decision.Dismiss, decide(Libre3WarmupState.Phase.READY))
        assertIs<Libre3IosNotices.Decision.Post>(decide(Libre3WarmupState.Phase.FAILED))
    }

    @Test
    fun thePresoakSlotUsesItsOwnWords() {
        val presoak = Libre3IosNotices(Libre3IosNotices.Texts.PRESOAK)

        val post = presoak.decide(Libre3WarmupState(phase = Libre3WarmupState.Phase.PAIRING), now)

        assertEquals(SourceStrings.libre3_ios_notice_presoak_pairing, assertIs<Libre3IosNotices.Decision.Post>(post).text)
    }
}
