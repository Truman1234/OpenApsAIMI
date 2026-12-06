package app.aaps.plugins.libre3.gatt

/**
 * The Bluetooth link, seen from the driver.
 *
 * ⚠️ ASYNC IMPACT: Android answers on its own binder thread. Everything that has an order, that
 * is connect, discover, turn a channel on, write, must run on one dedicated executor, and only one
 * write may be outstanding at a time. Android 13 and later refuse a second write with an error.
 * The waiting methods block that executor on purpose, so they must never be called from the main
 * thread and never from the thread that reads NFC.
 */
interface Libre3GattClient {

    fun connect(deviceAddress: String)

    /**
     * Drops the link and nothing else.
     *
     * No command is written to the sensor when a link ends. See `Libre3DisconnectPolicy`.
     */
    fun disconnect()

    fun isConnected(): Boolean

    /**
     * Asks the platform for a slower, or for the usual, connection interval on this link.
     *
     * This does not change how often the sensor sends. The sensor decides that, and it is once a
     * minute whatever we ask for. What changes is how often our own radio has to wake up for this
     * link, which is what another job on the same radio, a pump setup, is short of.
     *
     * The peer may refuse the change and the platform may round it, so nothing here is guaranteed.
     * Nothing breaks when it is refused: the link simply keeps the interval it had.
     *
     * Default is to do nothing, so a link that has no say in this does not have to say so.
     *
     * @param enabled true to ask for the low power interval, false to go back to the usual one.
     */
    fun setLowPower(enabled: Boolean) = Unit

    /** Turns a channel on or off, and waits for the sensor to confirm. */
    fun setNotify(characteristic: String, enabled: Boolean): Boolean

    /**
     * Writes one whole message, cut into pieces by [Libre3BleFraming], each piece carrying the
     * place it belongs at.
     *
     * For the certificate and the challenge channels only.
     */
    fun write(characteristic: String, payload: ByteArray)

    /**
     * Writes bytes exactly as they are, with no place marker in front.
     *
     * The command channel works this way. A command sent through [write] would arrive as
     * `00 00 11` instead of `11`, and the sensor would not understand it.
     */
    fun writeRaw(characteristic: String, payload: ByteArray)

    /**
     * Writes one sealed backfill request to the control channel (`PATCH_CONTROL`), with a response.
     *
     * This is the only way to that channel. [write] and [writeRaw] refuse it, see
     * [refuseControlChannel]. The frame is built and checked by `Libre3BleSession.sendBackfillRequest`,
     * which can only make the two backfill requests, so nothing else, and above all not the command
     * that ends the sensor, can be sent through here.
     *
     * Default is to write nothing and say so, for a test link that has no control channel.
     *
     * @return true when the sensor confirmed the write.
     */
    fun writeBackfillRequest(frame: ByteArray): Boolean = false

    /**
     * Waits for one message piece exactly as the sensor sent it.
     *
     * The command channel answers in single pieces that must not be touched, because the first
     * byte is the answer itself and not a counter.
     *
     * @return the piece, or null when the wait ran out or the link dropped.
     */
    fun awaitNotifyRaw(characteristic: String, timeoutMs: Long): ByteArray?

    /**
     * Waits until a channel has delivered a whole message of [exactly] bytes.
     *
     * The pieces carry a counter as their first byte, which is dropped while they are put back
     * together. For the certificate and the challenge channels only.
     *
     * @return the message, or null when the wait ran out or the link dropped.
     */
    fun awaitNotify(characteristic: String, exactly: Int, timeoutMs: Long): ByteArray?

    /**
     * Waits for the next piece from any of the seven data channels of a running session.
     *
     * One stream is used rather than one wait per channel, because a session receives glucose and
     * sensor health messages mixed together and must not miss either.
     *
     * @return which channel it came from, as one of the [Libre3BluetoothUuids] texts, and the
     *   piece as sent. Null when the wait ran out or the link dropped.
     */
    fun awaitDataPlaneNotify(timeoutMs: Long): Pair<String, ByteArray>?
}

/**
 * Stops a general write from reaching the control channel of the sensor.
 *
 * That channel also takes the command that ends a sensor for good, so only
 * [Libre3GattClient.writeBackfillRequest] may write to it.
 */
fun refuseControlChannel(characteristic: String) {
    check(!characteristic.equals(Libre3BluetoothUuids.PATCH_CONTROL, ignoreCase = true)) {
        "the control channel of the sensor may only take a backfill request"
    }
}
