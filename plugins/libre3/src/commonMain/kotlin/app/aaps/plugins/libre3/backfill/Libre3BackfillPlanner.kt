package app.aaps.plugins.libre3.backfill

/**
 * Decides when one session asks the sensor for the values it missed, and from where.
 *
 * Pure: it holds no link and reads no clock. The driver asks [next] what to send now, sends it, and
 * reports back with [onSent]. Everything else it learns through the `on...` calls. That keeps the
 * timing rules testable without a sensor.
 *
 * The steps, after the first live reading of a session (`_docs/libre3_backfill_plan.md`):
 *
 * 1. **Historical request** (step 2 of the plan) from (last stored life counter - 10), at most 180
 *    back. Left out when the gap is so recent that the sensor has no 5 minute value for it yet.
 * 2. **Clinical request** (step 3) for the last 30 minutes, once no history page came for 1.5 s, or
 *    15 s after the historical request at the latest. A second command while pages still arrive is
 *    refused by the sensor. Up to three tries, 2 s and 4 s apart.
 * 3. **Second historical request** (step 4) 22 minutes after the first live reading, for the tail
 *    the sensor had not stored yet at the reconnect. Only sent when a 5 minute slot in the gap is
 *    still empty by then. The 5 minute value inside every live reading usually fills that tail
 *    already, and a write that is not needed is not made.
 *
 * Nothing is asked when there was no gap, and nothing at all after the step that ends the session's
 * plan. A request that fails is tried again, three times at most per session.
 *
 * @param lastStoredLifeCount the highest life counter stored before this session, or -1 when not
 *   known.
 */
class Libre3BackfillPlanner(private val lastStoredLifeCount: Int) {

    enum class Stage { WAIT_FIRST_READING, HISTORICAL_DUE, DRAINING, CLINICAL_DUE, TAIL_WAIT, DONE }

    var stage: Stage = Stage.WAIT_FIRST_READING
        private set

    /** Why the plan ended, for the log. Null while it runs. */
    var endReason: String? = null
        private set

    private var firstLiveLifeCount = -1
    private var firstLiveAtMs = 0L
    private var newestLiveLifeCount = -1

    /** Lowest life counter that this session still has to fill. */
    private var gapStart = -1
    private var historicalFrom = -1
    private var clinicalFrom = -1

    private var historicalSentAtMs = 0L
    private var lastPageAtMs = 0L
    private var clinicalTries = 0
    private var failures = 0
    private var notBeforeMs = 0L

    /** Every life counter this session has a value for, from any source. */
    private val covered = HashSet<Int>()

    /** A usable live reading arrived. The first one starts the plan. */
    fun onLiveReading(lifeCount: Int, nowMs: Long) {
        covered.add(lifeCount)
        if (lifeCount > newestLiveLifeCount) newestLiveLifeCount = lifeCount
        if (stage != Stage.WAIT_FIRST_READING) return
        firstLiveLifeCount = lifeCount
        firstLiveAtMs = nowMs
        val known = lastStoredLifeCount in 0 until lifeCount
        if (known && lifeCount - lastStoredLifeCount <= 1) {
            end("no gap, last stored $lastStoredLifeCount, now $lifeCount")
            return
        }
        val oldest = maxOf(lifeCount - MAX_LOOK_BACK, Libre3BackfillCommand.MIN_FROM_LIFE_COUNT)
        gapStart = if (known) lastStoredLifeCount + 1 else oldest
        historicalFrom = maxOf(if (known) lastStoredLifeCount - OVERLAP else oldest, oldest)
        clinicalFrom = maxOf(lifeCount - CLINICAL_WINDOW, historicalFrom, Libre3BackfillCommand.MIN_FROM_LIFE_COUNT)
        // The sensor stores a 5 minute value about 17 minutes late. A gap that started after that
        // has nothing in the history yet, so only the clinical stream can fill it.
        stage = if (gapStart > lifeCount - HISTORIC_LAG) Stage.CLINICAL_DUE else Stage.HISTORICAL_DUE
    }

    /** A value of this life counter is known now, from a page, a clinical record or a live reading. */
    fun onCovered(lifeCount: Int) {
        covered.add(lifeCount)
    }

    /** A history page arrived. Keeps the clinical request back until the pages have stopped. */
    fun onHistoricalPage(nowMs: Long) {
        lastPageAtMs = nowMs
    }

    /** @return the request to send now, or null when nothing is due. */
    fun next(nowMs: Long): Libre3BackfillCommand? {
        if (nowMs < notBeforeMs) return null
        return when (stage) {
            Stage.HISTORICAL_DUE -> Libre3BackfillCommand.historical(historicalFrom)

            Stage.DRAINING       -> {
                val quietSince = maxOf(lastPageAtMs, historicalSentAtMs)
                if (nowMs - quietSince >= DRAIN_QUIET_MS || nowMs - historicalSentAtMs >= DRAIN_MAX_MS) {
                    stage = Stage.CLINICAL_DUE
                    Libre3BackfillCommand.clinical(clinicalFrom)
                } else {
                    null
                }
            }

            Stage.CLINICAL_DUE   -> Libre3BackfillCommand.clinical(clinicalFrom)

            Stage.TAIL_WAIT      -> {
                if (nowMs - firstLiveAtMs < TAIL_DELAY_MS) return null
                val missing = firstMissingSlot()
                if (missing == null) {
                    end("the tail is complete, no second request needed")
                    null
                } else {
                    Libre3BackfillCommand.historical(maxOf(missing - HISTORICAL_SPACING, Libre3BackfillCommand.MIN_FROM_LIFE_COUNT))
                }
            }

            Stage.WAIT_FIRST_READING, Stage.DONE -> null
        }
    }

    /**
     * How long the driver may wait for a sensor message before it should ask [next] again, or null
     * when no step is waiting on time.
     */
    fun msUntilDue(nowMs: Long): Long? {
        val due = when (stage) {
            Stage.HISTORICAL_DUE, Stage.CLINICAL_DUE -> notBeforeMs
            Stage.DRAINING                           -> minOf(maxOf(lastPageAtMs, historicalSentAtMs) + DRAIN_QUIET_MS, historicalSentAtMs + DRAIN_MAX_MS)
            Stage.TAIL_WAIT                          -> maxOf(firstLiveAtMs + TAIL_DELAY_MS, notBeforeMs)
            Stage.WAIT_FIRST_READING, Stage.DONE     -> return null
        }
        return (due - nowMs).coerceAtLeast(0L)
    }

    /** Reports how the write of [command] went. */
    fun onSent(command: Libre3BackfillCommand, ok: Boolean, nowMs: Long) {
        when (stage) {
            Stage.HISTORICAL_DUE -> if (ok) {
                historicalSentAtMs = nowMs
                lastPageAtMs = 0L
                stage = Stage.DRAINING
            } else {
                failed(nowMs, RETRY_AFTER_FAILURE_MS)
            }

            Stage.CLINICAL_DUE   -> if (ok) {
                stage = Stage.TAIL_WAIT
            } else {
                clinicalTries++
                if (clinicalTries >= CLINICAL_BACKOFFS_MS.size + 1) {
                    // The history and the 5 minute value of the live readings still cover the gap at
                    // 5 minute steps, and the tail request can still run.
                    stage = Stage.TAIL_WAIT
                    failures++
                    if (failures >= MAX_FAILURES) end("gave up after $failures failed requests")
                } else {
                    notBeforeMs = nowMs + CLINICAL_BACKOFFS_MS[clinicalTries - 1]
                }
            }

            Stage.TAIL_WAIT      -> if (ok) end("second historical request sent ($command)") else failed(nowMs, RETRY_AFTER_FAILURE_MS)

            Stage.WAIT_FIRST_READING, Stage.DRAINING, Stage.DONE -> Unit
        }
    }

    /** Ends the plan for this session, for a reason outside the plan, such as an error. */
    fun stop(reason: String) {
        if (stage != Stage.DONE) end(reason)
    }

    private fun failed(nowMs: Long, retryAfterMs: Long) {
        failures++
        if (failures >= MAX_FAILURES) {
            end("gave up after $failures failed requests")
        } else {
            notBeforeMs = nowMs + retryAfterMs
        }
    }

    private fun end(reason: String) {
        stage = Stage.DONE
        endReason = reason
    }

    /**
     * The oldest 5 minute slot of the gap that still has no value, or null when there is none.
     *
     * Only slots the sensor must have stored by now are looked at: up to about 17 minutes before
     * the newest live reading.
     */
    private fun firstMissingSlot(): Int? {
        val last = newestLiveLifeCount - HISTORIC_LAG
        var slot = ((gapStart + HISTORICAL_SPACING - 1) / HISTORICAL_SPACING) * HISTORICAL_SPACING
        while (slot <= last) {
            if (slot !in covered) return slot
            slot += HISTORICAL_SPACING
        }
        return null
    }

    companion object {

        /** Life counters asked again before the last stored one, so both sides of the gap close. */
        const val OVERLAP = 10

        /** The oldest a request reaches back, in life counters (minutes): 3 hours. */
        const val MAX_LOOK_BACK = 180

        /** Clinical values are only asked for this many minutes, so a long gap is not filled at 1 minute steps. */
        const val CLINICAL_WINDOW = 30

        /** How late the sensor stores a 5 minute value, in minutes. */
        const val HISTORIC_LAG = 17

        const val HISTORICAL_SPACING = 5

        /** No history page for this long means the pages have stopped. */
        const val DRAIN_QUIET_MS = 1_500L

        /** The clinical request waits no longer than this after the historical one. */
        const val DRAIN_MAX_MS = 15_000L

        /** Waits between the clinical tries. */
        val CLINICAL_BACKOFFS_MS = longArrayOf(2_000L, 4_000L)

        /** When the second historical request is due, after the first live reading. */
        const val TAIL_DELAY_MS = 22L * 60L * 1000L

        /** A failed historical request is tried again after about one live reading. */
        const val RETRY_AFTER_FAILURE_MS = 60_000L

        /** Failed requests per session before the plan stops until the next session. */
        const val MAX_FAILURES = 3
    }
}
