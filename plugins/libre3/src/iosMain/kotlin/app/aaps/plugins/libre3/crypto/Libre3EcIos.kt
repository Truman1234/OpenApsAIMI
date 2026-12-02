package app.aaps.plugins.libre3.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH

/**
 * The iOS half of the curve work.
 *
 * The arithmetic is [Libre3P256Math], plain Kotlin, because Apple offers no big number type that
 * Kotlin can reach, and CryptoKit is Swift only. Only two things come from the system: the secure
 * random ([libre3SecureRandom], `arc4random_buf`) and SHA-256 (CommonCrypto).
 *
 * Until 2026-12-02 every function here threw "not written for this platform yet". This comment
 * then said no iOS build could reach them, because the pairing tables were missing on Apple. That
 * was wrong: a real Libre 3 Plus started on an iPhone reached [libre3P256ScalarMultiply] and failed
 * every connect with that message.
 */

internal actual fun libre3P256GenerateKeyPair(): Libre3P256KeyPairBytes =
    Libre3P256Math.generateKeyPair(libre3SecureRandom())

internal actual fun libre3P256ValidateKeyMaterial(privateScalarBE: ByteArray, publicPoint65: ByteArray): Unit =
    Libre3P256Math.validateKeyMaterial(privateScalarBE, publicPoint65)

internal actual fun libre3P256SharedSecret(privateScalarBE: ByteArray, peerPoint65: ByteArray): ByteArray =
    Libre3P256Math.sharedSecret(privateScalarBE, peerPoint65)

internal actual fun libre3VerifyEcdsaSha256(
    signerPoint65: ByteArray,
    payload: ByteArray,
    derSignature: ByteArray,
): Boolean = Libre3P256Math.verifyEcdsa(signerPoint65, sha256(payload), derSignature)

internal actual fun libre3P256ScalarMultiply(
    scalarWindowLE: ByteArray,
    sensorPointXYBE: ByteArray,
): Libre3P256Window70 = Libre3P256Math.scalarMultiplyWindow(scalarWindowLE, sensorPointXYBE)

/** SHA-256 from CommonCrypto, the same call as `IosTidepoolOAuth.sha256`. */
@OptIn(ExperimentalForeignApi::class, ExperimentalUnsignedTypes::class)
private fun sha256(input: ByteArray): ByteArray {
    val out = UByteArray(CC_SHA256_DIGEST_LENGTH)
    input.usePinned { inPin ->
        out.usePinned { outPin ->
            CC_SHA256(if (input.isEmpty()) null else inPin.addressOf(0), input.size.convert(), outPin.addressOf(0))
        }
    }
    return out.toByteArray()
}
