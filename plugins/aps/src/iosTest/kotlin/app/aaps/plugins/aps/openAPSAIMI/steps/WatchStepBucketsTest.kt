package app.aaps.plugins.aps.openAPSAIMI.steps

import app.aaps.core.data.model.SC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WatchStepBucketsTest {

    private val bucket = IosStepBuckets.BUCKET_MS

    /** A moment in the middle of bucket [key]. */
    private fun middleOf(key: Long) = IosStepBuckets.startOfKeyMs(key) + bucket / 2

    /** The end of bucket [key], where the watch puts the time stamp of its package. */
    private fun endOf(key: Long) = IosStepBuckets.startOfKeyMs(key) + bucket

    private val nowKey = 6_000_000L
    private val now = middleOf(nowKey)

    private fun row(
        key: Long,
        s5: Int, s10: Int, s15: Int,
        device: String = UnifiedActivityProviderMTR.APPLE_WATCH_DEVICE,
        duration: Long = bucket,
    ) = SC(
        timestamp = endOf(key), duration = duration,
        steps5min = s5, steps10min = s10, steps15min = s15, steps30min = 0, steps60min = 0, steps180min = 0,
        device = device,
    )

    @Test
    fun `a fresh package fills its bucket and the two before`() {
        val buckets = watchStepBuckets(listOf(row(nowKey - 1, s5 = 30, s10 = 50, s15 = 60)), now)

        assertEquals(mapOf(nowKey - 1 to 30, nowKey - 2 to 20, nowKey - 3 to 10), buckets)
    }

    @Test
    fun `the cache reads the last finished bucket as the 5 minute value`() {
        val cache = IosStepCache { now }
        cache.update(watchStepBuckets(listOf(row(nowKey - 1, s5 = 30, s10 = 50, s15 = 60)), now)!!, now)

        assertEquals(30, cache.singleBucket(1))
        assertEquals(60, cache.windowSum(6))
    }

    @Test
    fun `a newer package replaces what an older one said about the same bucket`() {
        val rows = listOf(
            row(nowKey - 2, s5 = 10, s10 = 10, s15 = 10),
            // The watch counted more for bucket nowKey - 2 by the next package
            row(nowKey - 1, s5 = 5, s10 = 17, s15 = 17),
        )

        val buckets = watchStepBuckets(rows, now)!!

        assertEquals(5, buckets[nowKey - 1])
        assertEquals(12, buckets[nowKey - 2])
        assertEquals(0, buckets[nowKey - 3])
    }

    @Test
    fun `only the 5 minute rows of the watch count`() {
        val rows = listOf(
            row(nowKey - 1, s5 = 30, s10 = 30, s15 = 30),
            row(nowKey - 1, s5 = 999, s10 = 999, s15 = 999, duration = 30L * 60L * 1000L),
            row(nowKey - 1, s5 = 777, s10 = 777, s15 = 777, device = UnifiedActivityProviderMTR.HEALTHKIT_DEVICE),
        )

        assertEquals(30, watchStepBuckets(rows, now)!![nowKey - 1])
    }

    @Test
    fun `no package for WATCH_FRESH_MS means the watch does not deliver`() {
        val lastKey = nowKey - 4
        val rows = listOf(row(lastKey, s5 = 30, s10 = 50, s15 = 60))

        assertEquals(30, watchStepBuckets(rows, endOf(lastKey) + IosHeartRateSync.WATCH_FRESH_MS)!![lastKey])
        assertNull(watchStepBuckets(rows, endOf(lastKey) + IosHeartRateSync.WATCH_FRESH_MS + 1))
    }

    @Test
    fun `no watch rows means null, not zero`() {
        assertNull(watchStepBuckets(emptyList(), now))
    }

    @Test
    fun `buckets older than the longest window are dropped`() {
        val oldKey = nowKey - IosStepBuckets.BUCKETS_TO_KEEP - 5
        val rows = listOf(row(oldKey, s5 = 30, s10 = 30, s15 = 30), row(nowKey - 1, s5 = 1, s10 = 1, s15 = 1))

        val buckets = watchStepBuckets(rows, now)!!

        assertNull(buckets[oldKey])
        assertEquals(1, buckets[nowKey - 1])
    }
}
