package app.aaps.plugins.libre3.backfill

import app.aaps.plugins.libre3.crypto.Libre3DataPlaneCrypto
import app.aaps.plugins.libre3.crypto.Libre3PacketKind
import app.aaps.plugins.libre3.parse.Libre3DataFrame
import app.aaps.plugins.libre3.parse.Libre3ParseException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class Libre3BackfillRecordsTest {

    /** Session key and nonce part of the live capture in RoundWhiteDiscKit `DataPlaneTests` at pin `e66da6c`. */
    private val crypto = Libre3DataPlaneCrypto(hex("7c536d2ec3c76c741a776de85596959d"), hex("00000000bcc696a2"))

    /** A real history page from a real sensor, decrypted and read the whole way. */
    @Test
    fun aCapturedHistoryPageIsReadBack() {
        val frame = Libre3DataFrame.parse(hex("4637aa722274876d69a34f20096c49adced70100"))
        val packet = crypto.decryptTryingAllKinds(frame.encrypted, frame.sequenceNumber)
        assertEquals(Libre3PacketKind.KIND_4, packet.kind)
        assertEquals("98036d006b0069006e006a006500", packet.plaintext.toHex())

        val page = Libre3HistoricalPage.parse(packet.plaintext)
        assertEquals(920, page.startLifeCount)
        assertEquals(945, page.endLifeCount)
        assertEquals(listOf(109, 107, 105, 110, 106, 101), page.rawValues)
        assertEquals(listOf(920, 925, 930, 935, 940, 945), page.values.map { it.lifeCount })
    }

    /** The write side: what the driver sends must be what the sensor reads as kind 0 with that number. */
    @Test
    fun aSealedRequestOpensAgainAsKindZero() {
        val plaintext = Libre3BackfillCommand.historical(907).checkedPlaintext()
        val sealed = crypto.encrypt(plaintext, 1, Libre3PacketKind.KIND_0)
        // 7 plain bytes plus a 4 byte tag, then 2 bytes of number make the 13 byte frame.
        assertEquals(11, sealed.size)
        val frame = Libre3DataFrame.parse(sealed + byteArrayOf(0x01, 0x00))
        assertEquals(1, frame.sequenceNumber)
        val packet = crypto.decryptTryingAllKinds(frame.encrypted, frame.sequenceNumber)
        assertEquals(Libre3PacketKind.KIND_0, packet.kind)
        assertContentEquals(plaintext, packet.plaintext)
    }

    @Test
    fun aClinicalRecordGivesTheValueOfItsOwnMinute() {
        // lifeCount 1000, three raw words, a reserved zero, 123 mg/dL now, 118 mg/dL as last 5 minute value.
        val record = Libre3ClinicalRecord.parse(hex("e803" + "1111" + "2222" + "330e" + "0000" + "7b00" + "7600"))
        assertEquals(1000, record.lifeCount)
        assertEquals(123, record.rawMgdl)
    }

    @Test
    fun aRecordOfTheWrongSizeIsRefused() {
        assertFailsWith<Libre3ParseException> { Libre3HistoricalPage.parse(ByteArray(13)) }
        assertFailsWith<Libre3ParseException> { Libre3ClinicalRecord.parse(ByteArray(29)) }
    }

    @Test
    fun aStoredValueBecomesASampleOnlyWhenItIsUsable() {
        val activatedAt = 1_700_000_000_000L
        fun sample(lifeCount: Int, raw: Int, newest: Int = 2000, wear: Int? = 20_160) =
            Libre3BackfillValue(lifeCount, raw).toSampleOrNull(activatedAt, wear, warmupMinutes = 60, newestLiveLifeCount = newest)

        val ok = assertNotNull(sample(1000, 123))
        assertEquals(123.0, ok.mgdl)
        assertEquals(activatedAt + 1000L * 60_000L, ok.timestampMs)
        assertNull(ok.trendArrowRaw)

        // Mapped into the shown range like a live value.
        assertEquals(39.0, sample(1000, 20)?.mgdl)
        assertEquals(501.0, sample(1000, 700)?.mgdl)
        // No number, in warm-up, after the end, not older than the newest live reading, no start time.
        assertNull(sample(1000, 0))
        assertNull(sample(1000, 1200))
        assertNull(sample(30, 123))
        assertNull(sample(1000, 123, wear = 900))
        assertNull(sample(2000, 123))
        assertNull(Libre3BackfillValue(1000, 123).toSampleOrNull(0L, 20_160, 60, 2000))
    }
}
