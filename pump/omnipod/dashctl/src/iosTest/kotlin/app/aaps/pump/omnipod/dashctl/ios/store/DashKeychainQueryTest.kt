package app.aaps.pump.omnipod.dashctl.ios.store

import app.aaps.pump.omnipod.dashctl.session.DashPodStateRead
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checks that the Keychain can parse the queries of [DashKeychainStateStore].
 *
 * A test binary has no Keychain of its own, so a real round trip cannot run here: a well formed
 * query comes back "not available" or "not found". What a test can tell apart is a query that iOS
 * cannot parse at all, because that check comes first and answers `errSecParam` (-50). The store
 * built its queries as a Kotlin `Map` until 2026-12-02 and answered -50 on every phone, so the pod
 * state was never stored. This is the same check as `AppleKeychainQueryTest` in `:implementation`.
 */
class DashKeychainQueryTest {

    private val store = DashKeychainStateStore(service = "app.aaps.pump.omnipod.dash.test", account = "query-shape")

    @Test
    fun `a read is never refused as a malformed query`() {
        val read = store.read()

        if (read is DashPodStateRead.Unreadable) {
            assertFalse(read.reason.contains("status -50"), "the Keychain could not parse the query: ${read.reason}")
        }
    }

    @Test
    fun `a delete answers instead of throwing`() {
        assertTrue(runCatching { store.clear() }.isSuccess, "clear threw")
    }
}
