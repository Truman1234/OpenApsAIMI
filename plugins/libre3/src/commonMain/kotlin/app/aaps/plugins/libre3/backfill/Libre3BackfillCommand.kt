package app.aaps.plugins.libre3.backfill

/**
 * Which stored stream of the sensor a backfill request asks for.
 *
 * @param wireValue the second byte of the request.
 */
enum class Libre3BackfillStream(val wireValue: Byte) {

    /** One value every 5 minutes, answered on `HISTORIC_DATA`. */
    HISTORICAL(0x00),

    /** One value every minute, answered on `CLINICAL_DATA`. */
    CLINICAL(0x01),
}

/**
 * The only two commands this driver may ever write to the control channel of the sensor.
 *
 * The control channel (`PATCH_CONTROL`) also takes `05 00 00 00 00 00 00`, which ends the sensor for
 * good. the owner of this fork allowed one narrow exception to the rule "never write to that channel": the two
 * backfill requests, and nothing else. This class is how that exception stays narrow:
 *
 * - the constructor is private, so a request can only be built by [historical] or [clinical];
 * - the stream is an enum with exactly two members;
 * - [checkedPlaintext] checks the bytes again right before they are encrypted, so a future change
 *   that breaks the layout fails loudly instead of sending something else.
 *
 * Layout, 7 plain bytes: `01 <stream> 01 <lifeCount, 2 bytes little endian> 00 00`. The sensor then
 * sends every stored value with a life counter of at least [fromLifeCount], and stops by itself.
 *
 * Ported from RoundWhiteDiscKit `DataPlane/PatchControlCommand.swift` at pin `e66da6c` (MIT), test
 * vectors from its `DataPlaneTests`. LibreLoop `LibreLoopSensorMonitor.issueBackfill` sends the same.
 */
class Libre3BackfillCommand private constructor(
    val stream: Libre3BackfillStream,
    val fromLifeCount: Int,
) {

    /**
     * The 7 plain bytes, checked.
     *
     * @throws IllegalStateException when the bytes are not a backfill request. This can only happen
     *   after a code change, and then nothing must be written.
     */
    fun checkedPlaintext(): ByteArray {
        val bytes = byteArrayOf(
            COMMAND_BACKFILL,
            stream.wireValue,
            SELECTOR,
            (fromLifeCount and 0xFF).toByte(),
            ((fromLifeCount shr 8) and 0xFF).toByte(),
            0x00,
            0x00,
        )
        check(isBackfillRequest(bytes)) { "refused to build a control command that is not a backfill request" }
        return bytes
    }

    override fun toString(): String = "${stream.name.lowercase()} >= $fromLifeCount"

    override fun equals(other: Any?): Boolean =
        other is Libre3BackfillCommand && other.stream == stream && other.fromLifeCount == fromLifeCount

    override fun hashCode(): Int = 31 * stream.hashCode() + fromLifeCount

    companion object {

        const val PLAINTEXT_SIZE = 7

        /** Lowest life counter that may be asked for. The sensor ignores a request from 0. */
        const val MIN_FROM_LIFE_COUNT = 1

        /** Highest life counter that fits in the two bytes of the request. */
        const val MAX_FROM_LIFE_COUNT = 0xFFFF

        private const val COMMAND_BACKFILL: Byte = 0x01
        private const val SELECTOR: Byte = 0x01

        /** Asks for the 5 minute values with a life counter of at least [fromLifeCount]. */
        fun historical(fromLifeCount: Int): Libre3BackfillCommand = of(Libre3BackfillStream.HISTORICAL, fromLifeCount)

        /** Asks for the 1 minute values with a life counter of at least [fromLifeCount]. */
        fun clinical(fromLifeCount: Int): Libre3BackfillCommand = of(Libre3BackfillStream.CLINICAL, fromLifeCount)

        private fun of(stream: Libre3BackfillStream, fromLifeCount: Int): Libre3BackfillCommand {
            require(fromLifeCount in MIN_FROM_LIFE_COUNT..MAX_FROM_LIFE_COUNT) {
                "a backfill request needs a life counter from $MIN_FROM_LIFE_COUNT to $MAX_FROM_LIFE_COUNT, not $fromLifeCount"
            }
            return Libre3BackfillCommand(stream, fromLifeCount)
        }

        /**
         * True only for the bytes of a backfill request: 7 bytes, first `01`, second `00` or `01`,
         * third `01`, last two `00`, and a life counter that is not 0.
         *
         * This is the last check before anything goes to the control channel.
         */
        fun isBackfillRequest(bytes: ByteArray): Boolean {
            if (bytes.size != PLAINTEXT_SIZE) return false
            if (bytes[0] != COMMAND_BACKFILL) return false
            if (bytes[1] != Libre3BackfillStream.HISTORICAL.wireValue && bytes[1] != Libre3BackfillStream.CLINICAL.wireValue) return false
            if (bytes[2] != SELECTOR) return false
            if (bytes[5] != 0x00.toByte() || bytes[6] != 0x00.toByte()) return false
            val lifeCount = (bytes[3].toInt() and 0xFF) or ((bytes[4].toInt() and 0xFF) shl 8)
            return lifeCount >= MIN_FROM_LIFE_COUNT
        }
    }
}
