package app.aaps.plugins.libre3.backfill

import app.aaps.plugins.libre3.gatt.Libre3BluetoothUuids
import app.aaps.plugins.libre3.gatt.refuseControlChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The two requests that are the only allowed writes to the control channel of the sensor.
 *
 * In `commonTest`, so they run on Kotlin/Native too: iOS is where this driver is used.
 */
class Libre3BackfillCommandTest {

    /** Vectors from RoundWhiteDiscKit `DataPlaneTests` at pin `e66da6c`. */
    @Test
    fun requestBytesMatchTheUpstreamVectors() {
        assertEquals("01000105000000", Libre3BackfillCommand.historical(5).checkedPlaintext().toHex())
        assertEquals("01010101000000", Libre3BackfillCommand.clinical(1).checkedPlaintext().toHex())
        assertEquals("0100018b030000", Libre3BackfillCommand.historical(907).checkedPlaintext().toHex())
    }

    /** The guard test of the plan: over every input, the first byte is `01` and nothing else can come out. */
    @Test
    fun everyPossibleRequestIsABackfillRequest() {
        for (lifeCount in Libre3BackfillCommand.MIN_FROM_LIFE_COUNT..Libre3BackfillCommand.MAX_FROM_LIFE_COUNT) {
            for (bytes in listOf(
                Libre3BackfillCommand.historical(lifeCount).checkedPlaintext(),
                Libre3BackfillCommand.clinical(lifeCount).checkedPlaintext(),
            )) {
                assertEquals(7, bytes.size)
                assertEquals(0x01.toByte(), bytes[0])
                assertTrue(bytes[1] == 0x00.toByte() || bytes[1] == 0x01.toByte())
                assertEquals(0x01.toByte(), bytes[2])
                assertEquals(lifeCount, (bytes[3].toInt() and 0xFF) or ((bytes[4].toInt() and 0xFF) shl 8))
                assertEquals(0x00.toByte(), bytes[5])
                assertEquals(0x00.toByte(), bytes[6])
            }
        }
    }

    @Test
    fun aRequestFromZeroOrOutsideTwoBytesCannotBeBuilt() {
        assertFailsWith<IllegalArgumentException> { Libre3BackfillCommand.historical(0) }
        assertFailsWith<IllegalArgumentException> { Libre3BackfillCommand.clinical(-1) }
        assertFailsWith<IllegalArgumentException> { Libre3BackfillCommand.historical(0x10000) }
    }

    @Test
    fun theLastCheckRefusesEverythingElse() {
        // The command that ends a sensor for good.
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("05000000000000")))
        // The other known commands: event log and factory data.
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("04000000000000")))
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("06000000000000")))
        // A third stream, another selector, something in the last bytes, from 0, a wrong length.
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("01020105000000")))
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("01000005000000")))
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("01000105000100")))
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("01000100000000")))
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("010001050000")))
        assertFalse(Libre3BackfillCommand.isBackfillRequest(hex("0100010500000000")))
        assertTrue(Libre3BackfillCommand.isBackfillRequest(hex("01010101000000")))
    }

    @Test
    fun aGeneralWriteCannotReachTheControlChannel() {
        assertFailsWith<IllegalStateException> { refuseControlChannel(Libre3BluetoothUuids.PATCH_CONTROL) }
        assertFailsWith<IllegalStateException> { refuseControlChannel(Libre3BluetoothUuids.PATCH_CONTROL.lowercase()) }
        refuseControlChannel(Libre3BluetoothUuids.SEC_COMMAND_RESPONSE)
        refuseControlChannel(Libre3BluetoothUuids.SEC_CERT_DATA)
    }
}

internal fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

internal fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
