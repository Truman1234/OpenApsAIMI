package app.aaps.plugins.aps.openAPSBoost

import app.aaps.core.data.format.NumberFormat
import kotlin.math.floor

/**
 * Small helpers that replace JVM-only calls in the Boost code, so it compiles for iOS too.
 *
 * Boost was written for Android and used `Math.round` and `String.format`. These helpers give the
 * same numbers on every platform. Only [boostRound] can change a dose, so it copies the JVM rule
 * exactly.
 */

/**
 * Same result as `java.lang.Math.round(Double)`: rounds half up (towards positive infinity),
 * and NaN gives 0. `kotlin.math.roundToLong` throws on NaN, so it is not used here.
 */
internal fun boostRound(x: Double): Long =
    if (x.isNaN()) 0L else floor(x + 0.5).toLong()

/** Text with one decimal, for log lines only. NaN gives "NA". */
internal fun boostFmt1(x: Double): String = if (x.isNaN()) "NA" else NumberFormat.DECIMAL_1.format(x)

/** Text with two decimals, for log lines only. NaN gives "NA". */
internal fun boostFmt2(x: Double): String = if (x.isNaN()) "NA" else NumberFormat.DECIMAL_2.format(x)

/** Text with no decimals, for log lines only. NaN gives "NA". */
internal fun boostFmt0(x: Double): String = if (x.isNaN()) "NA" else NumberFormat.INTEGER.format(x)
