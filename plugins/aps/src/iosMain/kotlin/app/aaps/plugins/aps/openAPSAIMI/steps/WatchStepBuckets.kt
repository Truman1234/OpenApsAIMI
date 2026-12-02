package app.aaps.plugins.aps.openAPSAIMI.steps

import app.aaps.core.data.model.SC

/**
 * Step buckets from the rows the AAPS app on the Apple Watch sends, or `null` when the watch does not
 * deliver right now.
 *
 * The watch sends a package every 5 minutes, like a Wear OS watch: six rows with the same values, one
 * per window (5, 10, 15, 30, 60 and 180 minutes, in `duration`), so an automation rule that looks up
 * the row of its own window finds one. Only the 5 minute rows are read here.
 *
 * Each 5 minute row describes the bucket that ended at its time stamp. The watch uses the same 5 minute
 * grid as [IosStepBuckets] (`WatchHealth.swift`), so the bucket is `keyOf(timestamp - 1)`:
 * - `steps5min` is that bucket,
 * - `steps10min - steps5min` the one before,
 * - `steps15min - steps10min` the one before that.
 * So one or two lost packages do not leave a hole. Rows are read from old to new, and a newer row
 * replaces what an older one said about the same bucket, because the watch may have counted more
 * steps by then. A bucket no row covers counts as 0.
 *
 * The watch counts as delivering while its newest 5 minute row is at most [IosHeartRateSync.WATCH_FRESH_MS]
 * old. Otherwise this returns `null`, and the caller reads HealthKit as before. The watch sends steps
 * only for minutes it was worn, so a watch on the charger turns into `null` here, not into a fake 0.
 *
 * @param rows step rows of the last 3 hours, from any device. Rows of other devices are ignored.
 */
internal fun watchStepBuckets(rows: List<SC>, nowMs: Long): Map<Long, Int>? {
    val watchRows = rows
        .filter { it.device == UnifiedActivityProviderMTR.APPLE_WATCH_DEVICE && it.duration == IosStepBuckets.BUCKET_MS }
        .sortedBy { it.timestamp }
    val newest = watchRows.lastOrNull() ?: return null
    if (nowMs - newest.timestamp > IosHeartRateSync.WATCH_FRESH_MS) return null

    val buckets = HashMap<Long, Int>()
    for (row in watchRows) {
        val key = IosStepBuckets.keyOf(row.timestamp - 1)
        buckets[key - 2] = (row.steps15min - row.steps10min).coerceAtLeast(0)
        buckets[key - 1] = (row.steps10min - row.steps5min).coerceAtLeast(0)
        buckets[key] = row.steps5min.coerceAtLeast(0)
    }
    val oldestKept = IosStepBuckets.keyOf(nowMs) - IosStepBuckets.BUCKETS_TO_KEEP
    return buckets.filterKeys { it >= oldestKept }
}
