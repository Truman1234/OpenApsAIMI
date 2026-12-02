package app.aaps.plugins.libre3

import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import kotlin.concurrent.Volatile

/**
 * Where the driver's log lines go on iPhone.
 *
 * The driver is shared code and has no logger of its own, so the iOS host hands it the AAPS logger
 * when it is built (`Libre3IosHost`). From then on every line lands in `Documents/AAPS/logs/aaps.log`
 * under the `BGSOURCE` tag, next to the lines the plugin itself writes. That is the file a person
 * can copy off the phone when a sensor fails, which is why this matters.
 *
 * One difference from Android: there slf4j writes every line, here info and warning lines follow the
 * `BGSOURCE` switch of the AAPS log settings. Errors are always written. The switch is on by default.
 *
 * Before the host has set [logger], for example in a test binary, a line goes to standard output,
 * which Xcode shows. A line is never dropped without a trace.
 */
object Libre3IosLog {

    @Volatile
    var logger: AAPSLogger? = null
}

internal actual fun libre3LogWrite(level: Libre3LogLevel, message: String, cause: Throwable?) {
    // Lines normally start with a LIBRE3_ marker. One that does not gets the tag, so a search for
    // LIBRE3 still finds every driver line.
    val line = if (message.startsWith(Libre3LogMarkers.TAG)) message else "${Libre3LogMarkers.TAG} $message"
    val logger = Libre3IosLog.logger
    if (logger == null) {
        val suffix = if (cause == null) "" else " cause=$cause"
        println("${level.name} $line$suffix")
        return
    }
    when (level) {
        Libre3LogLevel.INFO  -> logger.info(LTag.BGSOURCE, line)
        Libre3LogLevel.WARN  -> logger.warn(LTag.BGSOURCE, line)
        Libre3LogLevel.ERROR -> if (cause == null) logger.error(LTag.BGSOURCE, line) else logger.error(LTag.BGSOURCE, line, cause)
    }
}
