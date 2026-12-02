package app.aaps.plugins.libre3.crypto

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec

/**
 * The shared [Libre3P256Math], which the iPhone uses, against the Android curve code on random
 * cases. If the two ever give different answers, an iPhone would pair differently from an Android
 * phone, so this has to stay green.
 */
class Libre3P256MathParityTest {

    private val random = SecureRandom()

    @Test
    fun `key agreement gives the Android secret`() {
        repeat(CASES) {
            val phone = libre3P256GenerateKeyPair()
            val sensor = libre3P256GenerateKeyPair()
            val android = libre3P256SharedSecret(phone.privateScalarBE, sensor.publicKey65)
            assertThat(Libre3P256Math.sharedSecret(phone.privateScalarBE, sensor.publicKey65)).isEqualTo(android)
        }
    }

    @Test
    fun `a new key pair has the public point Android computes`() {
        repeat(CASES) {
            val pair = Libre3P256Math.generateKeyPair { random.nextBytes(it) }
            // Both sides only reach the same secret when the new public point is right.
            val other = libre3P256GenerateKeyPair()
            assertThat(libre3P256SharedSecret(other.privateScalarBE, pair.publicKey65))
                .isEqualTo(libre3P256SharedSecret(pair.privateScalarBE, other.publicKey65))
            libre3P256ValidateKeyMaterial(pair.privateScalarBE, pair.publicKey65)
        }
    }

    @Test
    fun `a signature made by Android is accepted and a changed one is not`() {
        repeat(CASES) {
            val pair = libre3P256GenerateKeyPair()
            val payload = ByteArray(random.nextInt(300)).also { random.nextBytes(it) }
            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(privateKey(pair.privateScalarBE))
            signer.update(payload)
            val der = signer.sign()
            val digest = MessageDigest.getInstance("SHA-256").digest(payload)

            assertThat(Libre3P256Math.verifyEcdsa(pair.publicKey65, digest, der)).isTrue()
            assertThat(libre3VerifyEcdsaSha256(pair.publicKey65, payload, der)).isTrue()
            digest[0] = (digest[0].toInt() xor 1).toByte()
            assertThat(Libre3P256Math.verifyEcdsa(pair.publicKey65, digest, der)).isFalse()
        }
    }

    @Test
    fun `the first pairing multiply gives the Android window`() {
        repeat(CASES) {
            val window = ByteArray(70).also { random.nextBytes(it) }
            val point = libre3P256GenerateKeyPair().publicKey65.copyOfRange(1, 65)
            val android = libre3P256ScalarMultiply(window, point)
            val shared = Libre3P256Math.scalarMultiplyWindow(window, point)
            assertThat(shared.x70).isEqualTo(android.x70)
            assertThat(shared.y70).isEqualTo(android.y70)
        }
    }

    private fun privateKey(scalar: ByteArray): ECPrivateKey {
        val parameters = AlgorithmParameters.getInstance("EC")
        parameters.init(ECGenParameterSpec("secp256r1"))
        val spec = ECPrivateKeySpec(BigInteger(1, scalar), parameters.getParameterSpec(ECParameterSpec::class.java))
        return KeyFactory.getInstance("EC").generatePrivate(spec) as ECPrivateKey
    }

    private companion object {

        const val CASES = 50
    }
}
