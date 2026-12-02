package app.aaps.plugins.libre3.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Fixed answers for the shared P-256 code, made with `java.security` and with the Android
 * `BigInteger` multiply. These run on the JVM and on the iOS simulator, so the iPhone is checked
 * against the same numbers as Android. `Libre3P256MathParityTest` adds random cases on the JVM.
 */
class Libre3P256MathTest {

    @Test
    fun `two times the generator is the published point`() {
        val window = ByteArray(70).also { it[0] = 2 }
        val product = Libre3P256Math.scalarMultiplyWindow(window, G.copyOfRange(1, 65))
        assertContentEquals(hex(TWO_G_X), product.x70.copyOfRange(0, 32).reversedArray())
        assertContentEquals(hex(TWO_G_Y), product.y70.copyOfRange(0, 32).reversedArray())
        assertTrue(product.x70.copyOfRange(32, 70).all { it.toInt() == 0 })
    }

    @Test
    fun `the first pairing multiply gives the Android answer`() {
        val product = Libre3P256Math.scalarMultiplyWindow(hex(WINDOW), hex(PB).copyOfRange(1, 65))
        assertContentEquals(hex(WINDOW_X), product.x70)
        assertContentEquals(hex(WINDOW_Y), product.y70)
    }

    @Test
    fun `the shared secret is the one java security agrees on`() {
        assertContentEquals(hex(SECRET), Libre3P256Math.sharedSecret(hex(A), hex(PB)))
        assertContentEquals(hex(SECRET), Libre3P256Math.sharedSecret(hex(B), hex(PA)))
    }

    @Test
    fun `a signature made by java security is accepted`() {
        assertTrue(Libre3P256Math.verifyEcdsa(hex(PA), hex(DIGEST), hex(DER)))
    }

    @Test
    fun `the platform check hashes the payload itself`() {
        assertTrue(libre3VerifyEcdsaSha256(hex(PA), PAYLOAD.encodeToByteArray(), hex(DER)))
        assertFalse(libre3VerifyEcdsaSha256(hex(PA), (PAYLOAD + "!").encodeToByteArray(), hex(DER)))
    }

    @Test
    fun `a signature with another key or digest or value is refused`() {
        assertFalse(Libre3P256Math.verifyEcdsa(hex(PB), hex(DIGEST), hex(DER)))
        val otherDigest = hex(DIGEST).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse(Libre3P256Math.verifyEcdsa(hex(PA), otherDigest, hex(DER)))
        val otherSignature = hex(DER).also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertFalse(Libre3P256Math.verifyEcdsa(hex(PA), hex(DIGEST), otherSignature))
        assertFalse(Libre3P256Math.verifyEcdsa(hex(PA), hex(DIGEST), byteArrayOf(0x30, 0x00)))
    }

    @Test
    fun `a new key pair has the public point of its scalar`() {
        val pair = Libre3P256Math.generateKeyPair { out -> hex(A).copyInto(out) }
        assertContentEquals(hex(A), pair.privateScalarBE)
        assertContentEquals(hex(PA), pair.publicKey65)
    }

    @Test
    fun `a scalar of zero or of n and above is drawn again`() {
        var calls = 0
        val pair = Libre3P256Math.generateKeyPair { out ->
            calls++
            when (calls) {
                1 -> out.fill(0)
                2 -> out.fill(0xFF.toByte())
                else -> hex(B).copyInto(out)
            }
        }
        assertTrue(calls == 3)
        assertContentEquals(hex(PB), pair.publicKey65)
    }

    @Test
    fun `good key material passes and bad key material is refused`() {
        Libre3P256Math.validateKeyMaterial(hex(A), hex(PA))
        assertFailsWith<Libre3CryptoException> { Libre3P256Math.validateKeyMaterial(ByteArray(32), hex(PA)) }
        assertFailsWith<Libre3CryptoException> { Libre3P256Math.validateKeyMaterial(hex(N), hex(PA)) }
        val offCurve = hex(PA).also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertFailsWith<Libre3CryptoException> { Libre3P256Math.validateKeyMaterial(hex(A), offCurve) }
    }

    @Test
    fun `the first pairing multiply refuses what Android refuses`() {
        val point = G.copyOfRange(1, 65)
        assertFailsWith<Libre3CryptoException> { Libre3P256Math.scalarMultiplyWindow(ByteArray(70), point) }
        assertFailsWith<Libre3CryptoException> { Libre3P256Math.scalarMultiplyWindow(ByteArray(69), point) }
        val offCurve = point.copyOf().also { it[63] = (it[63].toInt() xor 1).toByte() }
        assertFailsWith<Libre3CryptoException> {
            Libre3P256Math.scalarMultiplyWindow(ByteArray(70).also { it[0] = 1 }, offCurve)
        }
        // n times any point is the point at infinity.
        val nWindow = ByteArray(70).also { hex(N).reversedArray().copyInto(it) }
        assertFailsWith<Libre3CryptoException> { Libre3P256Math.scalarMultiplyWindow(nWindow, point) }
    }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private companion object {

        val G = byteArrayOf(0x04) +
            ByteArray(32) { "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296".substring(2 * it, 2 * it + 2).toInt(16).toByte() } +
            ByteArray(32) { "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5".substring(2 * it, 2 * it + 2).toInt(16).toByte() }

        const val N = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
        const val TWO_G_X = "7cf27b188d034f7e8a52380304b51ac3c08969e277f21b35a60b48fc47669978"
        const val TWO_G_Y = "07775510db8ed040293d9ac69f7430dbba7dade63ce982299e04b79d227873d1"

        const val A = "c88f01f510d9ac3f70a292daa2316de544e9aab8afe84049c62a9c57862d1433"
        const val PA = "04dad0b65394221cf9b051e1feca5787d098dfe637fc90b9ef945d0c3772581180" +
            "5271a0461cdb8252d61f1c456fa3e59ab1f45b33accf5f58389e0577b8990bb3"
        const val B = "c6ef9c5d78ae012a011164acb397ce2088685d8f06bf9be0b283ab46476bee53"
        const val PB = "04d12dfb5289c8d4f81208b70270398c342296970a0bccb74c736fc7554494bf63" +
            "56fbf3ca366cc23e8157854c13c58d6aac23f046ada30f8353e74f33039872ab"
        const val SECRET = "d6840f6b42f6edafd13116e0e12565202fef8e9ece7dce03812464d04b9442de"

        const val PAYLOAD = "Libre 3 pairing test payload"
        const val DIGEST = "069264f8c2af74f723bf3564770a152bf7b91772a1ae717dc0497649d4c77733"
        const val DER = "3045022100e6b83313ab90a9e1b7a6545fabb4e2eac3ac3d5cfbc8db5fc2e6df2509b57c91" +
            "022023a10a2d4fdc39af40ca6ffdfbad411d5febf0990a26f2b97f94918f2319de5a"

        const val WINDOW = "0b30557a9fc4e90e33587da2c7ec11365b80a5caef14395e83a8cdf2173c6186abd0f51a" +
            "3f6489aed3f81d42678cb1d6fb20456a8fb4d9fe23486d92b7dc01264b7095badf04"
        const val WINDOW_X = "60b524da448970201d3a60413b0a6cad1d1c24828fbd691f86960ff4388e329a" +
            "0000000000000000000000000000000000000000000000000000000000000000000000000000"
        const val WINDOW_Y = "5d4b5f9b89a15b3cd37ee789f749123c3cf3cbc8c7293ef5904f9721ba4338d5" +
            "0000000000000000000000000000000000000000000000000000000000000000000000000000"
    }
}
