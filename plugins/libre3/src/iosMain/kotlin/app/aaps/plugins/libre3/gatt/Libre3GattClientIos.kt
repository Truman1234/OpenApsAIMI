package app.aaps.plugins.libre3.gatt

import app.aaps.core.interfaces.concurrent.AapsLock
import app.aaps.core.interfaces.concurrent.withLock
import app.aaps.core.interfaces.pump.ble.session.BleAdapterState
import app.aaps.core.interfaces.pump.ble.session.BleCentralEvent
import app.aaps.core.interfaces.pump.ble.session.CoreBluetoothCentral
import app.aaps.plugins.libre3.Libre3Log
import app.aaps.plugins.libre3.Libre3LogMarkers
import app.aaps.plugins.libre3.Libre3LogMask
import app.aaps.plugins.libre3.libre3Sleep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.TimeSource

/**
 * [Libre3GattClient] on CoreBluetooth.
 *
 * It does what `Libre3GattClientAndroid` does, in the same order, because the order is the
 * sensor's and not the platform's: find the sensor, connect, discover the two services, then one
 * channel change or one write at a time, each one waited for.
 *
 * ## Finding the sensor without a MAC
 *
 * The driver hands [connect] the sensor's Bluetooth address from the NFC step. iOS never shows a
 * MAC, so the address is turned into the name a Libre 3 advertises (the MAC without colons) and the
 * peripheral is found by that name. Its iPhone identifier is then kept in [Libre3IosPeripheralBook].
 *
 * A connect therefore goes like this:
 *
 * 1. When an identifier is known, connect it directly and scan for the name at the same time. iOS
 *    keeps the connect request open, also while the app is in the background, and wakes the app
 *    when the sensor comes. In the foreground the scan is much faster: on a real sensor the direct
 *    request alone did not come up within 30 seconds, while a scan found the sensor in 1 to 6
 *    seconds. So whichever answers first wins.
 * 2. When no identifier is known yet, scan for the name and connect what was found. This only
 *    works while the app is in the foreground: a scan without a service filter finds nothing in
 *    the background.
 *
 * ## What CoreBluetooth cannot do, and what this does instead
 *
 * - **Connection interval.** There is no `requestConnectionPriority` on iOS. [setLowPower] logs
 *   that the request was dropped, and does not claim a change nobody made.
 * - **Choosing notify or indicate.** `setNotifyValue` picks whichever the characteristic offers,
 *   which is what the Android client works out by hand.
 *
 * ⚠️ ASYNC IMPACT: [connect], [setNotify], the writes and every `await*` block the calling thread
 * until the central answers. The central answers on its own serial queue, so none of these may be
 * called from that queue or from the main thread. The driver calls them from its own executor.
 *
 * This class has no method that writes to the sensor's control channel on its own, and it must
 * not get one in this version. See `Libre3DisconnectPolicy`.
 */
internal class Libre3GattClientIos(
    private val central: CoreBluetoothCentral,
    private val radio: Libre3IosRadio,
    private val book: Libre3IosPeripheralBook,
) : Libre3GattClient {

    /** One write or one channel change at a time, as on Android. */
    private val opLock = AapsLock()

    /** Guards [inboxes] and [abandonedAnswers]. */
    private val stateLock = AapsLock()

    /** The iPhone identifier of the peripheral this client talks to, or null. */
    @Volatile
    private var linkId: String? = null

    @Volatile
    private var connected = false

    /** True once the link is gone. Anything that starts waiting after that gives up at once. */
    @Volatile
    private var linkDown = true

    /** True when [disconnect] ran during a search or a connect, so this attempt must stop. */
    @Volatile
    private var cancelled = false

    /** Set once [disconnect] has run, so the radio can drop this client. */
    @Volatile
    private var retired = false

    /**
     * Completed once per connect attempt: [READY_OK] when both services and their channels are
     * known, otherwise the reason they are not. A plain null for success could not be told apart
     * from a timeout.
     */
    @Volatile
    private var ready: CompletableDeferred<String>? = null

    /** How many services still have to report their channels before the link is ready. */
    @Volatile
    private var servicesLeft = 0

    /** The answer the running write or channel change waits for. */
    @Volatile
    private var operation: CompletableDeferred<Boolean>? = null

    /**
     * How many answers are still owed by operations that already gave up waiting.
     *
     * CoreBluetooth answers in the order it was asked, so the first answer after a wait ran out
     * belongs to the operation that gave up. Without this count that late answer would finish the
     * next operation early, with the old result. Same rule as on Android.
     */
    private var abandonedAnswers = 0

    /** The scan this client waits on, completed with the identifier of the sensor that was seen. */
    @Volatile
    private var scanWaiter: CompletableDeferred<String>? = null

    /** The device name the running scan looks for. */
    @Volatile
    private var scanName: String? = null

    /**
     * Pieces exactly as the sensor sent them, one queue per channel. Nothing is put together here,
     * for the reason given on [onValue].
     */
    private var inboxes = mutableMapOf<String, Channel<ByteArray>>()

    /** One mixed stream for the seven channels of a running session. */
    private val dataPlaneInbox = Channel<Pair<String, ByteArray>>(Channel.UNLIMITED)

    /**
     * True once CoreBluetooth reported the link of the running attempt as up, even if its channels
     * are not known yet. A link that comes up just as the time runs out is then given a little
     * more time instead of being thrown away.
     */
    @Volatile
    private var linkUp = false

    /**
     * The peripheral whose connect request was left open after a wait for it ran out (see
     * [awaitReady]), or null. iOS keeps that request, also while the app is asleep, and wakes the app
     * when the sensor comes back. It is cancelled only by [disconnect] or by a connect to another
     * peripheral.
     */
    @Volatile
    private var parkedId: String? = null

    /** True when the request in [parkedId] came up while no attempt was running. */
    @Volatile
    private var parkedUp = false

    /**
     * Peripherals whose request this client cancelled itself. iOS reports the end of such a request
     * as a link down with status 0, sometimes after a new request for the same peripheral has
     * already started. That report belongs to the old request and is dropped (see [onLink]). Guarded
     * by [stateLock].
     */
    private val cancelledByUs = mutableSetOf<String>()

    /** True after [disconnect]. A client that is connecting or connected is not retired. */
    fun isRetired(): Boolean = retired

    // -- link ------------------------------------------------------------------------------------

    override fun connect(deviceAddress: String) {
        cancelled = false
        retired = false
        // The session reconnects this same object, and the other slot may have dropped it from the
        // radio as finished in the meantime. Without this the link would wait for events that
        // never come.
        radio.attach(this)
        resetLink()
        if (!awaitPoweredOn()) return
        val deviceName = Libre3IosPeripheralBook.deviceNameOf(deviceAddress)
        val known = book.peripheralFor(deviceName)
        val next = if (known != null) {
            if (!radio.awaitHungUp(known, HANG_UP_WAIT_MS)) {
                Libre3Log.w("${Libre3LogMarkers.SESSION}: the restored link did not go down in time, connecting anyway")
            }
            if (cancelled) return
            Libre3Log.i(
                "${Libre3LogMarkers.SESSION}: connecting the known peripheral of " +
                    "${Libre3LogMask.mac(deviceAddress)}, scanning at the same time",
            )
            connectKnownWhileScanning(known, deviceName)
        } else {
            scanFor(deviceName, SCAN_TIMEOUT_MS)
        }
        if (connected || cancelled) return
        if (next == null) {
            Libre3Log.w("${Libre3LogMarkers.SCAN}: sensor ${Libre3LogMask.mac(deviceAddress)} was not seen")
            linkDown = true
            return
        }
        if (next != known) book.remember(deviceName, next)
        libre3Sleep(SCAN_HANDOFF_MS)
        if (cancelled) return
        resetLink()
        if (next == known) {
            // Never end an attempt on the known sensor with no request open: in the background a
            // scan finds nothing, and only an open request can wake the app (2 hours lost on
            // 2026-12-02 when this fell back to a scan).
            val latch = startConnect(known) ?: return
            awaitReady(latch, KNOWN_REQUEST_OPEN_MS, keepRequestOnTimeout = true)
        } else {
            tryConnect(next, CONNECT_TIMEOUT_MS)
        }
    }

    /**
     * Connects the known peripheral [known] and scans for [deviceName] at the same time.
     *
     * - The known link comes up first: done, the link is ready.
     * - The scan sees the known peripheral: it is on the air, so its open request gets
     *   [KNOWN_SEEN_WAIT_MS] to finish. If it does not, it is tried again with a fresh request.
     * - The scan sees another peripheral with the sensor's name: the known request is cancelled
     *   and the new one is tried. iOS can give the same sensor a new identifier.
     * - Neither answers in [CONNECT_TIMEOUT_MS]: the scan stops, but the request for the known
     *   peripheral stays open for up to [KNOWN_REQUEST_OPEN_MS]. In the background iOS wakes the
     *   app the moment the sensor is back. A request that is cancelled and asked again after every
     *   30 seconds only leaves gaps, and on a real phone in a pocket the link came up in exactly
     *   such a moment and was lost. The plugin's own watchdog still asks again after 5 minutes.
     *
     * @return the peripheral to connect next, or null when there is none: either the link is
     *   ready ([connected] is true) or the sensor was not seen.
     */
    private fun connectKnownWhileScanning(known: String, deviceName: String): String? {
        val latch = startConnect(known) ?: return scanFor(deviceName, SCAN_TIMEOUT_MS)
        val waiter = CompletableDeferred<String>()
        scanName = deviceName
        scanWaiter = waiter
        radio.requestScan(this)
        Libre3Log.i("${Libre3LogMarkers.SCAN}: looking for the sensor")
        // Null when the time ran out. Otherwise SCAN_ANSWER plus the identifier the scan saw, or
        // LINK_ANSWER when the connect request finished first.
        val first: String? = try {
            runBlocking {
                withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                    select {
                        latch.onAwait { LINK_ANSWER }
                        waiter.onAwait { SCAN_ANSWER + it }
                    }
                }
            }
        } finally {
            scanWaiter = null
            scanName = null
            radio.releaseScan(this)
        }
        if (cancelled) return null
        return when {
            first == null                 -> {
                if (!linkUp) {
                    Libre3Log.i(
                        "${Libre3LogMarkers.SESSION}: sensor not seen, keeping the request for the known " +
                            "peripheral open",
                    )
                }
                awaitReady(latch, if (linkUp) 0L else KNOWN_REQUEST_OPEN_MS, keepRequestOnTimeout = true)
                null
            }

            first == LINK_ANSWER          -> {
                if (awaitReady(latch, 0L)) return null
                if (cancelled) return null
                // Ask the known peripheral again with an open request. A scan alone would find
                // nothing in the background and leave nothing that can wake the app.
                Libre3Log.w("${Libre3LogMarkers.SESSION}: the known peripheral did not come up, asking it again")
                known
            }

            else                          -> {
                val seen = first.removePrefix(SCAN_ANSWER)
                when (seen) {
                    NOT_FOUND -> null

                    known     -> {
                        if (awaitReady(latch, KNOWN_SEEN_WAIT_MS)) return null
                        Libre3Log.w("${Libre3LogMarkers.SESSION}: the known peripheral is on the air but did not connect, asking again")
                        known
                    }

                    else      -> {
                        Libre3Log.i("${Libre3LogMarkers.SESSION}: the sensor came back under a new identifier")
                        closeLink(retire = false)
                        seen
                    }
                }
            }
        }
    }

    override fun disconnect() {
        // Link level only. No command is ever written to the sensor here.
        cancelled = true
        scanWaiter?.complete(NOT_FOUND)
        closeLink(retire = true)
    }

    override fun isConnected(): Boolean = connected && !linkDown && linkId != null

    override fun setLowPower(enabled: Boolean) {
        Libre3Log.w(
            "${Libre3LogMarkers.SESSION}: link low power=$enabled ignored, iOS cannot ask for a " +
                "connection interval",
        )
    }

    /** Wall clock time. It keeps running while the app sleeps, which is what [awaitReady] needs. */
    private fun wallClockMs(): Long = Clock.System.now().toEpochMilliseconds()

    /**
     * Waits a little for Bluetooth to be on.
     *
     * Right after the central is opened its state is still unknown, and it only turns to "on" a
     * moment later. A connect in that moment would be refused although nothing is wrong.
     */
    private fun awaitPoweredOn(): Boolean {
        var waited = 0L
        while (central.adapterState() != BleAdapterState.PoweredOn) {
            if (cancelled) return false
            if (waited >= ADAPTER_WAIT_MS) {
                Libre3Log.e("${Libre3LogMarkers.ERROR}: Bluetooth is not ready, state=${central.adapterState()}")
                linkDown = true
                return false
            }
            libre3Sleep(ADAPTER_POLL_MS)
            waited += ADAPTER_POLL_MS
        }
        return true
    }

    /**
     * Connects [peripheralId] and waits until both services and their channels are known.
     *
     * @return true when the link is ready. On false the link has already been cancelled.
     */
    private fun tryConnect(peripheralId: String, timeoutMs: Long): Boolean {
        val latch = startConnect(peripheralId) ?: return false
        return awaitReady(latch, timeoutMs)
    }

    /**
     * Asks CoreBluetooth to connect [peripheralId] and does not wait.
     *
     * @return the latch that [awaitReady] waits on, or null when CoreBluetooth does not know the
     *   peripheral.
     */
    private fun startConnect(peripheralId: String): CompletableDeferred<String>? {
        val parked = parkedId
        val parkedLinkUp = parked == peripheralId && parkedUp
        parkedId = null
        parkedUp = false
        if (parked != null && parked != peripheralId) cancelRequest(parked)
        val latch = CompletableDeferred<String>()
        servicesLeft = 0
        ready = latch
        linkId = peripheralId
        linkDown = false
        linkUp = false
        if (!central.connect(peripheralId)) {
            Libre3Log.w("${Libre3LogMarkers.SESSION}: CoreBluetooth does not know peripheral ***${peripheralId.takeLast(5)}")
            linkId = null
            ready = null
            linkDown = true
            return null
        }
        if (parkedLinkUp) {
            // The open request came up between two attempts. Its "link up" was heard while no
            // attempt owned it, so the channels are looked up now instead of waiting for it again.
            Libre3Log.i("${Libre3LogMarkers.SESSION}: the open request came up while waiting, discovering channels")
            linkUp = true
            central.discoverServices(peripheralId)
        }
        return latch
    }

    /**
     * Waits up to [timeoutMs] for the link started by [startConnect] to be ready.
     *
     * @return true when the link is ready. On false the link has already been cancelled.
     */
    private fun awaitReady(latch: CompletableDeferred<String>, timeoutMs: Long, keepRequestOnTimeout: Boolean = false): Boolean {
        val startMs = wallClockMs()
        var outcome = runBlocking { withTimeoutOrNull(timeoutMs) { latch.await() } }
        // A wait that ended much later than planned means the app was asleep. iOS may have woken
        // it for this very link, and its news can still be on the way. On 2026-12-03 the time limit
        // won that race and the link was thrown away, so the news gets a short moment first.
        if (outcome == null && !latch.isCompleted && !linkUp && !cancelled &&
            wallClockMs() - startMs - timeoutMs > WAKE_LATE_MS
        ) {
            Libre3Log.i("${Libre3LogMarkers.SESSION}: the app was asleep, waiting a moment for Bluetooth news")
            outcome = runBlocking { withTimeoutOrNull(WAKE_SETTLE_MS) { latch.await() } }
        }
        // A link that is already up when the time runs out only needs its channels. On a real
        // sensor it came up in the very second the limit was reached and was then thrown away.
        if (outcome == null && linkUp && !latch.isCompleted && !cancelled) {
            Libre3Log.i("${Libre3LogMarkers.SESSION}: the link came up late, waiting for its channels")
            outcome = runBlocking { withTimeoutOrNull(LINK_UP_GRACE_MS) { latch.await() } }
        }
        // The ready answer can land in the same moment as the time limit when iOS wakes the app
        // after a long sleep. A link that is ready is used, not cancelled.
        if (outcome == null && latch.isCompleted) outcome = runBlocking { latch.await() }
        if (outcome == READY_OK && !cancelled) {
            connected = true
            Libre3Log.i("${Libre3LogMarkers.SESSION}: link up, channels known")
            return true
        }
        if (outcome == null && keepRequestOnTimeout && !cancelled && !linkUp) {
            // Nothing answered at all. The request stays with iOS, so the app is woken when the
            // sensor is back, also during the pause before the driver's next attempt.
            Libre3Log.i("${Libre3LogMarkers.SESSION}: no answer, the request stays open so iOS can wake the app")
            parkedId = linkId
            connected = false
            linkDown = true
            ready = null
            linkId = null
            releaseWaiters()
            return false
        }
        Libre3Log.w("${Libre3LogMarkers.SESSION}: connect failed, ${outcome ?: "no answer in time"}")
        closeLink(retire = false)
        return false
    }

    /**
     * Looks for the sensor that advertises [deviceName].
     *
     * @return the iPhone identifier of that peripheral, or null when it was not seen in time.
     */
    private fun scanFor(deviceName: String, timeoutMs: Long): String? {
        val waiter = CompletableDeferred<String>()
        scanName = deviceName
        scanWaiter = waiter
        radio.requestScan(this)
        Libre3Log.i("${Libre3LogMarkers.SCAN}: looking for the sensor")
        return try {
            val found = runBlocking { withTimeoutOrNull(timeoutMs) { waiter.await() } }
            found?.takeIf { it != NOT_FOUND }
        } finally {
            scanWaiter = null
            scanName = null
            radio.releaseScan(this)
        }
    }

    /** Clears what a previous attempt left behind, so it cannot be read as part of this one. */
    private fun resetLink() {
        stateLock.withLock {
            inboxes = mutableMapOf()
            abandonedAnswers = 0
        }
        var taken = dataPlaneInbox.tryReceive()
        while (taken.isSuccess) taken = dataPlaneInbox.tryReceive()
        connected = false
    }

    private fun closeLink(retire: Boolean) {
        connected = false
        linkDown = true
        ready?.complete("link closed")
        ready = null
        releaseWaiters()
        val id = linkId
        linkId = null
        if (id != null) cancelRequest(id)
        if (retire) {
            parkedId?.let { if (it != id) cancelRequest(it) }
            parkedId = null
            retired = true
        }
    }

    /** Cancels the request for [id] and remembers that the link down which follows is ours. */
    private fun cancelRequest(id: String) {
        stateLock.withLock { cancelledByUs.add(id) }
        central.cancel(id)
    }

    // -- channels and writes ---------------------------------------------------------------------

    /**
     * Turns a channel on or off, and waits for the sensor to confirm.
     *
     * CoreBluetooth picks notifications or indications from what the characteristic offers, so
     * the choice the Android client makes by hand is made by the stack here.
     */
    override fun setNotify(characteristic: String, enabled: Boolean): Boolean {
        val id = linkId ?: return false
        if (linkDown) return false
        if (!enabled) {
            when (central.isNotifying(id, characteristic)) {
                null  -> {
                    Libre3Log.w("${Libre3LogMarkers.SESSION}: the sensor has no channel $characteristic")
                    return false
                }
                // Already off. CoreBluetooth may not answer a call that changes nothing, and a
                // missing answer would be counted as owed and then swallow the answer of the
                // next "on". So there is nothing to send and nothing to wait for.
                false -> return true
                true  -> Unit
            }
        }
        return opLock.withLock {
            val op = startOperation()
            val asked =
                if (enabled) central.enableNotify(id, characteristic, indicate = false)
                else central.disableNotify(id, characteristic)
            if (!asked) {
                operation = null
                Libre3Log.w("${Libre3LogMarkers.SESSION}: the sensor has no channel $characteristic")
                false
            } else {
                waitForOperation(op, OPERATION_TIMEOUT_MS)
            }
        }
    }

    override fun write(characteristic: String, payload: ByteArray) {
        refuseControlChannel(characteristic)
        // One piece at a time, each one confirmed before the next.
        for (piece in Libre3BleFraming.fragmentForWrite(payload)) writeOnce(characteristic, piece)
    }

    override fun writeRaw(characteristic: String, payload: ByteArray) {
        refuseControlChannel(characteristic)
        writeOnce(characteristic, payload)
    }

    override fun writeBackfillRequest(frame: ByteArray): Boolean =
        writeOnce(Libre3BluetoothUuids.PATCH_CONTROL, frame)

    /** @return true when the sensor confirmed the write. */
    private fun writeOnce(characteristic: String, bytes: ByteArray): Boolean {
        val id = linkId ?: return false
        if (linkDown) return false
        return opLock.withLock {
            val op = startOperation()
            if (!central.write(id, characteristic, bytes, withResponse = true)) {
                operation = null
                Libre3Log.w("${Libre3LogMarkers.SESSION}: the sensor has no channel $characteristic")
                false
            } else {
                waitForOperation(op, OPERATION_TIMEOUT_MS)
            }
        }
    }

    override fun awaitNotifyRaw(characteristic: String, timeoutMs: Long): ByteArray? =
        nextPiece(characteristic, timeoutMs)

    override fun awaitNotify(characteristic: String, exactly: Int, timeoutMs: Long): ByteArray? {
        // A fresh holder per message. A message that was cut short by a lost link must not leave
        // anything behind for the next one.
        val assembler = Libre3BleFraming.NotifyReassembler()
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val remaining = timeoutMs - start.elapsedNow().inWholeMilliseconds
            if (remaining <= 0L) return null
            val piece = nextPiece(characteristic, remaining) ?: return null
            if (piece.isEmpty()) return null
            try {
                assembler.feed(piece)
            } catch (e: Libre3FramingException) {
                // A piece was lost, so anything built from here would be wrong. The failure ends
                // the session attempt, and the next attempt builds a new client with empty queues.
                Libre3Log.w("${Libre3LogMarkers.SESSION}: ${e.message}")
                return null
            }
            if (assembler.availableBytes >= exactly) return assembler.take(exactly)
        }
    }

    override fun awaitDataPlaneNotify(timeoutMs: Long): Pair<String, ByteArray>? {
        if (linkDown) return null
        return runBlocking { withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { dataPlaneInbox.receive() } }
    }

    private fun nextPiece(characteristic: String, timeoutMs: Long): ByteArray? {
        // A wait that starts after the link is already gone would otherwise sit for the whole
        // timeout on a queue that nothing can ever fill.
        if (linkDown) return null
        val inbox = inboxFor(characteristic)
        return runBlocking { withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { inbox.receive() } }
    }

    private fun inboxFor(characteristic: String): Channel<ByteArray> =
        stateLock.withLock { inboxes.getOrPut(characteristic) { Channel(Channel.UNLIMITED) } }

    private fun startOperation(): CompletableDeferred<Boolean> =
        CompletableDeferred<Boolean>().also { operation = it }

    private fun waitForOperation(op: CompletableDeferred<Boolean>, timeoutMs: Long): Boolean {
        val answer = runBlocking { withTimeoutOrNull(timeoutMs) { op.await() } }
        operation = null
        if (answer == null) {
            // One owed answer per step that gave up, and never more than can still be in flight.
            stateLock.withLock { if (abandonedAnswers < MAX_OWED_ANSWERS) abandonedAnswers++ }
            Libre3Log.w("${Libre3LogMarkers.SESSION}: no answer from the sensor in ${timeoutMs}ms")
            return false
        }
        return answer
    }

    private fun finishOperation(ok: Boolean) {
        // An answer owed to an operation that already gave up is swallowed here, so it cannot
        // finish the operation that is running now.
        val owed = stateLock.withLock {
            if (abandonedAnswers > 0) {
                abandonedAnswers--
                true
            } else {
                false
            }
        }
        if (owed || linkDown) return
        operation?.complete(ok)
    }

    /**
     * Wakes everything that waits, so a dropped link never leaves the driver's thread stuck.
     *
     * A wait that has not started yet is covered by [linkDown], which is set before this runs.
     */
    private fun releaseWaiters() {
        // Without this a wait would end with the result of the previous operation, and a link
        // that dropped in the middle of opening the data channels would be read as success.
        operation?.complete(false)
        val all = stateLock.withLock { inboxes.values.toList() }
        all.forEach { it.trySend(LINK_LOST) }
        dataPlaneInbox.trySend(LINK_LOST_EVENT)
    }

    // -- central events --------------------------------------------------------------------------

    /**
     * Fed by [Libre3IosRadio]. Runs on the central's serial queue and must stay short.
     */
    fun onEvent(event: BleCentralEvent) {
        when (event) {
            is BleCentralEvent.ScanResult        -> onScanResult(event)
            is BleCentralEvent.Link              -> onLink(event)
            is BleCentralEvent.Services          -> onServices(event)
            is BleCentralEvent.Characteristics   -> onCharacteristics(event)
            is BleCentralEvent.DescriptorWritten -> if (event.id == linkId) finishOperation(event.status == 0)
            is BleCentralEvent.Written           -> if (event.id == linkId) finishOperation(event.status == 0)
            is BleCentralEvent.Value             -> onValue(event)
            is BleCentralEvent.Restored          -> onRestored(event)

            is BleCentralEvent.OperationFailed   ->
                Libre3Log.w("${Libre3LogMarkers.SESSION}: central ${event.operation} failed, ${event.message}")

            is BleCentralEvent.ScanFailed        ->
                Libre3Log.w("${Libre3LogMarkers.SCAN}: the scan failed, ${event.message}")

            // The adapter state is read from the central where a decision needs it. Listed rather
            // than hidden in an `else`, so a new event has to be looked at here.
            is BleCentralEvent.AdapterState      -> Unit
        }
    }

    private fun onScanResult(event: BleCentralEvent.ScanResult) {
        val waiter = scanWaiter ?: return
        val wanted = scanName ?: return
        if (event.name?.trim()?.uppercase() != wanted) return
        Libre3Log.i("${Libre3LogMarkers.SCAN}: sensor seen as ***${event.id.takeLast(5)} rssi=${event.rssi}")
        waiter.complete(event.id)
    }

    private fun onLink(event: BleCentralEvent.Link) {
        if (!event.connected && event.status == 0) {
            val ours = stateLock.withLock { cancelledByUs.remove(event.id) }
            if (ours) {
                // The end of a request this client cancelled. On 2026-12-02 it reached the new
                // request for the same sensor a moment later and was read as its failure.
                Libre3Log.i("${Libre3LogMarkers.SESSION}: end of a cancelled request ***${event.id.takeLast(5)} ignored")
                return
            }
        }
        if (event.id != linkId) {
            if (event.id == parkedId) parkedUp = event.connected && event.status == 0
            return
        }
        if (event.connected && event.status == 0) {
            linkUp = true
            Libre3Log.i("${Libre3LogMarkers.SESSION}: link up, discovering channels")
            central.discoverServices(event.id)
            return
        }
        connected = false
        linkDown = true
        Libre3Log.i("${Libre3LogMarkers.SESSION}: link down, status=${event.status}")
        ready?.complete("link down status=${event.status}")
        // Everything that waits must be woken, otherwise the driver thread would sit on a queue
        // that can never fill again.
        releaseWaiters()
    }

    private fun onServices(event: BleCentralEvent.Services) {
        if (event.id != linkId) return
        if (event.status != 0) {
            ready?.complete("service discovery status=${event.status}")
            return
        }
        val wanted = event.services.filter { service ->
            SENSOR_SERVICES.any { it.equals(service.uuid, ignoreCase = true) }
        }
        if (wanted.none { it.uuid.equals(Libre3BluetoothUuids.SERVICE, ignoreCase = true) }) {
            ready?.complete("the Libre 3 service is missing")
            return
        }
        servicesLeft = wanted.size
        wanted.forEach { central.discoverCharacteristics(event.id, it.uuid) }
    }

    private fun onCharacteristics(event: BleCentralEvent.Characteristics) {
        if (event.id != linkId) return
        if (SENSOR_SERVICES.none { it.equals(event.serviceUuid, ignoreCase = true) }) return
        if (event.status != 0) {
            ready?.complete("channel discovery status=${event.status}")
            return
        }
        servicesLeft--
        if (servicesLeft <= 0) ready?.complete(READY_OK)
    }

    /**
     * Keeps one arriving piece exactly as it came.
     *
     * Nothing is put together here on purpose. The command channel answers with one piece whose
     * first byte is the answer itself, the certificate and challenge channels send pieces that
     * carry a counter, and the data channels send pieces whose length is part of the meaning.
     *
     * The central reports the channel in lower case, the shared table is upper case, so the case
     * is put back here. Without that a glucose message would not match the channel it came on.
     */
    private fun onValue(event: BleCentralEvent.Value) {
        if (event.id != linkId) return
        val channel = event.characteristicUuid.uppercase()
        val piece = event.data.copyOf()
        if (channel in Libre3BluetoothUuids.DATA_PLANE_CHANNELS) {
            dataPlaneInbox.trySend(channel to piece)
            return
        }
        inboxFor(channel).trySend(piece)
    }

    /**
     * iOS started the app again. A restored id that is this client's link is dropped: nothing
     * this object believed about that link survived the relaunch. [Libre3IosRadio] releases the
     * peripherals themselves.
     */
    private fun onRestored(event: BleCentralEvent.Restored) {
        val id = linkId ?: return
        if (id !in event.ids) return
        Libre3Log.e("${Libre3LogMarkers.ERROR}: iOS handed back this client's link ***${id.takeLast(5)}, dropping it")
        closeLink(retire = true)
    }

    companion object {

        /** What the ready latch carries when the link really is ready. */
        private const val READY_OK = "ok"

        /** What a scan that was stopped by [disconnect] completes with. */
        private const val NOT_FOUND = ""

        /** The two services of a Libre 3. Only the first one is required to call the link ready. */
        private val SENSOR_SERVICES = listOf(Libre3BluetoothUuids.SERVICE, Libre3BluetoothUuids.SECURITY_SERVICE)

        /** Same as on Android. */
        const val CONNECT_TIMEOUT_MS = 30_000L

        /** How long to look for the sensor on the air. Same as on Android. */
        const val SCAN_TIMEOUT_MS = 20_000L

        /** Pause after the scan stops, so the radio can switch to a connect. Same as on Android. */
        const val SCAN_HANDOFF_MS = 400L

        /**
         * How long the open request for the known peripheral may still take once a scan has seen
         * that peripheral on the air. After that it is asked again with a fresh request.
         */
        const val KNOWN_SEEN_WAIT_MS = 5_000L

        /**
         * How long the request for the known peripheral stays open when neither it nor the scan
         * answered in [CONNECT_TIMEOUT_MS]. Below the plugin's 5 minute watchdog, so the normal
         * retry still gets its turn first.
         */
        const val KNOWN_REQUEST_OPEN_MS = 4L * 60_000L

        /** How long a connect waits for a restored link to the same sensor to end first. */
        const val HANG_UP_WAIT_MS = 5_000L

        /** Extra time for a link that is up but whose channels are not known yet. */
        const val LINK_UP_GRACE_MS = 10_000L

        /** A wait that ends this much later than planned means the app was asleep. */
        const val WAKE_LATE_MS = 30_000L

        /** How long a wait that ended after a sleep still listens for the news of the link. */
        const val WAKE_SETTLE_MS = 3_000L

        /** Marks that the connect request finished before the scan saw anything. */
        private const val LINK_ANSWER = "link"

        /** Put in front of the identifier a scan saw. */
        private const val SCAN_ANSWER = "scan:"

        /**
         * How long one write or one channel change may take. Same as on Android: the upstream
         * project measured about 1.6 seconds for one answer and settled on 15 seconds.
         */
        const val OPERATION_TIMEOUT_MS = 15_000L

        /** How long to wait for Bluetooth to turn on after the central was opened. */
        const val ADAPTER_WAIT_MS = 10_000L

        private const val ADAPTER_POLL_MS = 100L

        /** Upper bound on answers still owed by steps that gave up waiting. */
        const val MAX_OWED_ANSWERS = 2

        /** Put into every inbox when the link drops, so a waiting thread wakes up at once. */
        private val LINK_LOST = ByteArray(0)

        /** The same wake-up for the mixed stream of a running session. */
        private val LINK_LOST_EVENT = Libre3BluetoothUuids.GLUCOSE_DATA to LINK_LOST
    }
}
