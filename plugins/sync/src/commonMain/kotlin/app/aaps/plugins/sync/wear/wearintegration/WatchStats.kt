package app.aaps.plugins.sync.wear.wearintegration

import app.aaps.core.data.model.TDD
import app.aaps.core.interfaces.rx.weardata.EventData
import kotlin.math.sqrt

/**
 * The maths of the watch statistics page (`EventData.StatsData`), kept apart so it can be tested
 * without the whole `DataHandlerMobile`.
 */
internal object WatchStats {

    /** Readings under this are sensor errors, as in `TirCalculatorImpl` and the AGP statistics. */
    private const val MIN_VALID_MGDL = 39.0

    /**
     * Counts the readings below, in and above the range, with the same rules as `TirCalculatorImpl`
     * (the range includes [lowMgdl] and [highMgdl]), and their mean and standard deviation like the
     * AGP statistics of the phone. Null when there is no valid reading.
     */
    fun glucose(valuesMgdl: List<Double>, lowMgdl: Double, highMgdl: Double): EventData.StatsGlucose? {
        val valid = valuesMgdl.filter { it >= MIN_VALID_MGDL }
        if (valid.isEmpty()) return null
        val mean = valid.average()
        val sd = sqrt(valid.sumOf { (it - mean) * (it - mean) } / valid.size)
        return EventData.StatsGlucose(
            below = valid.count { it < lowMgdl },
            inRange = valid.count { it in lowMgdl..highMgdl },
            above = valid.count { it > highMgdl },
            meanMgdl = mean,
            sdMgdl = sd
        )
    }

    /** One day of insulin. A zero total means "not stored", as in the phone's TDD lists. */
    fun tdd(date: Long, tdd: TDD): EventData.StatsTdd =
        EventData.StatsTdd(
            date = date,
            basal = tdd.basalAmount,
            bolus = tdd.bolusAmount,
            total = if (tdd.totalAmount > 0) tdd.totalAmount else tdd.basalAmount + tdd.bolusAmount
        )
}
