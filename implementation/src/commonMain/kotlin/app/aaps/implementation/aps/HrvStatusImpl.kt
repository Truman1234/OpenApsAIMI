package app.aaps.implementation.aps

import app.aaps.core.interfaces.aps.HrvStatus
import app.aaps.core.interfaces.aps.HrvStatusSnapshot
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlin.concurrent.Volatile

/** Keeps the newest [HrvStatusSnapshot] in memory. It is not stored: after a restart AIMI writes it again. */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class HrvStatusImpl : HrvStatus {

    // Written on the AIMI thread, read on the watch thread. One reference, so @Volatile is enough.
    @Volatile
    private var last: HrvStatusSnapshot? = null

    override fun update(snapshot: HrvStatusSnapshot) {
        last = snapshot
    }

    override fun current(nowMs: Long, maxAgeMs: Long): HrvStatusSnapshot? =
        last?.takeIf { nowMs - it.updatedAtMs in 0..maxAgeMs }
}
