package app.aaps.plugins.libre3.nfc

import app.aaps.plugins.libre3.Libre3Log
import app.aaps.plugins.libre3.Libre3LogMarkers
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreNFC.NFCISO15693RequestFlagHighDataRate
import platform.CoreNFC.NFCISO15693TagProtocol
import platform.CoreNFC.NFCPollingISO15693
import platform.CoreNFC.NFCReaderTransceiveErrorTagResponseError
import platform.CoreNFC.NFCReaderSessionInvalidationErrorUserCanceled
import platform.CoreNFC.NFCTagProtocol
import platform.CoreNFC.NFCTagReaderSession
import platform.CoreNFC.NFCTagReaderSessionDelegateProtocol
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.create
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import platform.posix.memcpy
import kotlin.concurrent.Volatile

/**
 * iPhone side of the NFC step: shows the system NFC sheet, and runs one [Libre3NfcSession] on the
 * sensor that is held against the phone.
 *
 * It is the counterpart of `Libre3NfcReader` on Android, and keeps its two safety rules:
 *
 * - **One scan per sheet.** After a scan has stored a sensor the sheet is closed at once, so a
 *   second `A8` about a second later cannot replace the PIN the first scan just wrote. Bluetooth
 *   would then pair with a PIN the sensor no longer has.
 * - **Never on the main thread, never on the Bluetooth executor.** CoreNFC calls back on its own
 *   queue. The scan itself blocks while the sensor answers, so it runs on a separate queue of its
 *   own and waits there for each answer.
 *
 * ## The frame is taken apart again here
 *
 * [Libre3NfcSession] builds whole ISO 15693 frames, `flag || command || manufacturer || body`,
 * because Android sends exactly what it is given. CoreNFC builds the first three bytes itself and
 * only takes the command code and the body, so the frame is split here. The answer comes back
 * without the answer flag (CoreNFC reports a refusal as an error instead); the parsers in
 * `Libre3NfcCommands` accept that shape already, as the upstream Swift code does.
 *
 * ## No text of its own
 *
 * The driver module has no string resources. The words on the system sheet come from the caller
 * in [Libre3NfcSheetTexts], so they can be translated where the other strings are.
 *
 * Needs the "NFC Tag Reading" entitlement and `NFCReaderUsageDescription` in the app. Without
 * them [start] still returns, and iOS ends the sheet with an error at once.
 */
class Libre3NfcReaderIos(private val session: Libre3NfcSession) {

    /** The one queue the scan runs on. Not CoreNFC's queue: the scan waits there for answers. */
    @OptIn(ExperimentalForeignApi::class)
    private val scanQueue = dispatch_queue_create("app.aaps.nfc.libre3.scan", null)

    /** The queue CoreNFC calls back on. */
    @OptIn(ExperimentalForeignApi::class)
    private val nfcQueue = dispatch_queue_create("app.aaps.nfc.libre3.session", null)

    @Volatile
    private var running: Running? = null

    /** True when this iPhone can read NFC tags at all. False on the simulator and on an iPad. */
    fun isAvailable(): Boolean = NFCTagReaderSession.readingAvailable

    /**
     * Opens the system NFC sheet and waits for a sensor.
     *
     * @param onOutcome called once on the main thread, when a sensor was stored, when the scan
     *   failed, or when the sheet was closed without a scan.
     * @return false when this iPhone cannot read NFC, so the screen can say so. True also when a
     *   sheet is already open; that sheet keeps its own callback.
     */
    fun start(texts: Libre3NfcSheetTexts, onOutcome: (Libre3NfcOutcome) -> Unit): Boolean {
        if (!isAvailable()) return false
        if (running != null) {
            Libre3Log.i("${Libre3LogMarkers.NFC}: sheet already open")
            return true
        }
        val run = Running(texts, onOutcome)
        val delegate = SheetDelegate(run)
        val tagSession = NFCTagReaderSession(pollingOption = NFCPollingISO15693, delegate = delegate, queue = nfcQueue)
        run.tagSession = tagSession
        // Keeps the delegate alive. CoreNFC holds it only weakly.
        run.delegate = delegate
        running = run
        tagSession.alertMessage = texts.prompt
        tagSession.beginSession()
        Libre3Log.i("${Libre3LogMarkers.NFC}: sheet open")
        return true
    }

    /** Closes the sheet without a scan. Safe to call when no sheet is open. */
    fun cancel() {
        running?.tagSession?.invalidateSession()
    }

    /** Everything about one open sheet. A new sheet gets a new one, so nothing leaks across. */
    private inner class Running(val texts: Libre3NfcSheetTexts, val onOutcome: (Libre3NfcOutcome) -> Unit) {

        var tagSession: NFCTagReaderSession? = null
        var delegate: SheetDelegate? = null

        /** True while one tag is being read, so a second tag cannot start another `A8`. */
        @Volatile
        var busy = false

        /** True once [onOutcome] was called. The sheet's own end must not report a second time. */
        @Volatile
        var delivered = false

        fun deliver(outcome: Libre3NfcOutcome) {
            if (delivered) return
            delivered = true
            dispatch_async(dispatch_get_main_queue()) {
                if (running === this) running = null
                onOutcome(outcome)
            }
        }

        fun fail(failure: Libre3NfcFailure) {
            tagSession?.invalidateSessionWithErrorMessage(texts.failureText(failure))
            deliver(Libre3NfcOutcome.Failed(failure))
        }

        @OptIn(ExperimentalForeignApi::class)
        fun onTags(tags: List<*>) {
            if (busy || delivered) {
                Libre3Log.i("${Libre3LogMarkers.NFC}: extra tag ignored")
                return
            }
            val tag = tags.firstOrNull() as? NFCTagProtocol
            val iso = tag?.asNFCISO15693Tag()
            if (tag == null || iso == null) {
                fail(Libre3NfcFailure.NOT_A_LIBRE3_SENSOR)
                return
            }
            busy = true
            tagSession?.connectToTag(tag) { error ->
                if (error != null) {
                    Libre3Log.e("${Libre3LogMarkers.ERROR}: NFC connect failed, code=${error.code}")
                    busy = false
                    fail(Libre3NfcFailure.LINK_LOST)
                    return@connectToTag
                }
                // Off CoreNFC's queue, because the scan waits there for the tag's answers.
                dispatch_async(scanQueue) { runScan(iso) }
            }
        }

        private fun runScan(iso: NFCISO15693TagProtocol) {
            try {
                val result = session.scan(IosTransceiver(iso))
                // Closed before the screen is told, so a second A8 cannot start while the first
                // result is still being stored.
                tagSession?.alertMessage = texts.done
                tagSession?.invalidateSession()
                deliver(Libre3NfcOutcome.Stored(result))
            } catch (e: Libre3NfcException) {
                // The message is for the log and for support, never for the screen.
                Libre3Log.e("${Libre3LogMarkers.ERROR}: NFC scan failed, ${e.message}")
                busy = false
                fail(e.failure)
            } catch (e: Exception) {
                Libre3Log.e("${Libre3LogMarkers.ERROR}: NFC link failed, ${e::class.simpleName}")
                busy = false
                fail(Libre3NfcFailure.LINK_LOST)
            }
        }

        fun onInvalidated(error: NSError) {
            if (delivered) {
                if (running === this) running = null
                return
            }
            Libre3Log.i("${Libre3LogMarkers.NFC}: sheet closed, code=${error.code}")
            // The user closed the sheet, or it timed out with no sensor. Nothing was sent.
            deliver(Libre3NfcOutcome.Closed(userCancelled = error.code == NFCReaderSessionInvalidationErrorUserCanceled))
        }
    }

    /** CoreNFC holds its delegate weakly; [Running.delegate] keeps this one alive. */
    private class SheetDelegate(private val run: Running) : NSObject(), NFCTagReaderSessionDelegateProtocol {

        override fun tagReaderSessionDidBecomeActive(session: NFCTagReaderSession) {
            Libre3Log.i("${Libre3LogMarkers.NFC}: reader on")
        }

        override fun tagReaderSession(session: NFCTagReaderSession, didInvalidateWithError: NSError) {
            run.onInvalidated(didInvalidateWithError)
        }

        override fun tagReaderSession(session: NFCTagReaderSession, didDetectTags: List<*>) {
            run.onTags(didDetectTags)
        }
    }

    /**
     * One command at a time to the tag, waited for on the calling thread.
     *
     * Takes the whole frame [Libre3NfcSession] built and hands CoreNFC only what it wants: the
     * command code and the body. The flag byte and the manufacturer code are added by CoreNFC.
     */
    private class IosTransceiver(private val tag: NFCISO15693TagProtocol) : Libre3NfcTransceiver {

        @OptIn(ExperimentalForeignApi::class)
        override fun transceive(frame: ByteArray): ByteArray {
            if (!Libre3NfcCommands.isForThisManufacturer(frame)) {
                throw Libre3NfcException("frame is not for this manufacturer", Libre3NfcFailure.NOT_A_LIBRE3_SENSOR)
            }
            val code = frame[1].toInt() and 0xFF
            val body = frame.copyOfRange(HEADER_SIZE, frame.size)
            val answer = CompletableDeferred<Pair<ByteArray?, NSError?>>()
            tag.customCommandWithRequestFlag(
                NFCISO15693RequestFlagHighDataRate,
                customCommandCode = code.toLong(),
                customRequestParameters = body.toNsData(),
            ) { data, error -> answer.complete(data?.toByteArray() to error) }
            val (data, error) = runBlocking { withTimeoutOrNull(COMMAND_TIMEOUT_MS) { answer.await() } }
                ?: throw Libre3NfcException("no answer from the sensor in ${COMMAND_TIMEOUT_MS}ms", Libre3NfcFailure.LINK_LOST)
            if (error != null) {
                val refused = error.code == NFCReaderTransceiveErrorTagResponseError
                throw Libre3NfcException(
                    "command 0x${code.toString(16)} failed, code=${error.code}",
                    if (refused) Libre3NfcFailure.SENSOR_REFUSED else Libre3NfcFailure.LINK_LOST,
                )
            }
            if (data == null || data.isEmpty()) {
                throw Libre3NfcException("the sensor sent an empty answer", Libre3NfcFailure.LINK_LOST)
            }
            return data
        }
    }

    private companion object {

        /** `flag || command || manufacturer`, the part CoreNFC builds itself. */
        const val HEADER_SIZE = 3

        /** How long one answer may take. The tag answers in milliseconds; this only catches a hang. */
        const val COMMAND_TIMEOUT_MS = 5_000L
    }
}

/** The words on the system NFC sheet, supplied by the screen so they can be translated. */
data class Libre3NfcSheetTexts(
    /** Shown while the sheet waits for the sensor. */
    val prompt: String,
    /** Shown for a moment after the sensor was stored. */
    val done: String,
    /** Shown when the scan failed. */
    val failureText: (Libre3NfcFailure) -> String,
)

/** How one NFC sheet ended. */
sealed interface Libre3NfcOutcome {

    /** A sensor was read and handed to the store. Check [Libre3NfcScanResult.readyForBle]. */
    data class Stored(val result: Libre3NfcScanResult) : Libre3NfcOutcome

    /** The scan failed. The screen picks the text for [failure]. */
    data class Failed(val failure: Libre3NfcFailure) : Libre3NfcOutcome

    /** The sheet closed without a scan: the user closed it, or no sensor came in time. */
    data class Closed(val userCancelled: Boolean) : Libre3NfcOutcome
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length) }
    return out
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun ByteArray.toNsData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = size.toULong()) }
}
