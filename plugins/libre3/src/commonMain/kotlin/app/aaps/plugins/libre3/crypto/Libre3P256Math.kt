package app.aaps.plugins.libre3.crypto

/**
 * P-256 curve arithmetic in plain Kotlin, for platforms that have no big number type.
 *
 * iOS uses this. Apple has no big number type that Kotlin can reach, and CryptoKit is Swift only,
 * so the curve work of the pairing is done here. Android keeps its `java.security` and
 * `BigInteger` code (`Libre3EcAndroid`, `Libre3P256Android`); a test on the JVM checks that both
 * give the same answers, and the shared vectors in `Libre3P256MathTest` run on both platforms.
 *
 * Numbers are eight 32 bit words, low word first. A field value is always below the prime `p`.
 * Points are kept in Jacobian form (X, Y, Z), so a step needs no division; only the final
 * conversion back to X and Y divides once.
 *
 * **This is not constant time.** It branches on the bits of the scalar, like the Android multiply
 * of the first pairing (see the note in `Libre3P256Android`). The keys it works with are kept in
 * the app's own settings file, so a reader who could time this code already has an easier way in.
 *
 * ⚠️ As for every curve function of this driver: a wrong answer does not fail, it pairs wrongly.
 * Change this only together with its tests.
 */
internal object Libre3P256Math {

    private const val WORDS = 8
    private const val MASK = 0xFFFFFFFFL

    /** The prime of the field. */
    private val P = fromHex("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff")

    /** The order of the group. */
    private val N = fromHex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")

    /** The `b` of the curve y² = x³ - 3x + b. */
    private val B = fromHex("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b")

    private val GX = fromHex("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296")
    private val GY = fromHex("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")

    private val ZERO = IntArray(WORDS)
    private val ONE = IntArray(WORDS).also { it[0] = 1 }

    /** p - 2 and n - 2, the exponents of Fermat's inverse. */
    private val P_MINUS_2 = subRaw(P, ONE.copyOf().also { it[0] = 2 }).first
    private val N_MINUS_2 = subRaw(N, ONE.copyOf().also { it[0] = 2 }).first

    // ---------------------------------------------------------------------------------------------
    // Public part: what the platform functions of `Libre3Ec.kt` need.

    /** A fresh key pair: a scalar in [1, n-1] from [random], and its point. */
    fun generateKeyPair(random: Libre3RandomSource): Libre3P256KeyPairBytes {
        val scalarBytes = ByteArray(32)
        while (true) {
            random.nextBytes(scalarBytes)
            val scalar = fromBytesBE(scalarBytes, 0)
            if (isZero(scalar) || compare(scalar, N) >= 0) continue
            val point = toAffine(scalarMultiply(scalarBytes, GX, GY))
                ?: throw Libre3CryptoException("the new public point is at infinity")
            return Libre3P256KeyPairBytes(
                privateScalarBE = scalarBytes.copyOf(),
                publicKey65 = point65(point.first, point.second),
            )
        }
    }

    /**
     * Refuses a scalar outside [1, n-1] and a point that is not on the curve.
     *
     * @throws Libre3CryptoException when either is not usable.
     */
    fun validateKeyMaterial(privateScalarBE: ByteArray, publicPoint65: ByteArray) {
        if (privateScalarBE.size != 32) {
            throw Libre3CryptoException("this key material does not belong to the P-256 curve: the scalar is ${privateScalarBE.size} bytes")
        }
        val scalar = fromBytesBE(privateScalarBE, 0)
        if (isZero(scalar) || compare(scalar, N) >= 0) {
            throw Libre3CryptoException("this key material does not belong to the P-256 curve: the scalar is out of range")
        }
        if (readPoint65(publicPoint65) == null) {
            throw Libre3CryptoException("this key material does not belong to the P-256 curve: the point is not on the curve")
        }
    }

    /**
     * The ECDH shared secret: the X coordinate of `scalar * peer`, 32 bytes, high byte first. This is
     * what `KeyAgreement("ECDH")` gives on Android.
     */
    fun sharedSecret(privateScalarBE: ByteArray, peerPoint65: ByteArray): ByteArray {
        val peer = readPoint65(peerPoint65)
            ?: throw Libre3CryptoException("the peer point is not on the P-256 curve")
        val scalar = fromBytesBE(privateScalarBE.takeLastPadded(32), 0)
        if (privateScalarBE.size > 32 || isZero(scalar) || compare(scalar, N) >= 0) {
            throw Libre3CryptoException("the private scalar is out of range")
        }
        val product = toAffine(scalarMultiply(privateScalarBE, peer.first, peer.second))
            ?: throw Libre3CryptoException("the shared secret is the point at infinity")
        return toBytesBE(product.first)
    }

    /**
     * ECDSA check with SHA-256. The caller hashes the payload, so this needs no hash function.
     *
     * @param digest the SHA-256 of the signed payload, 32 bytes.
     * @return false, never a throw, for a key or a signature that cannot be read.
     */
    fun verifyEcdsa(signerPoint65: ByteArray, digest: ByteArray, derSignature: ByteArray): Boolean {
        if (digest.size != 32) return false
        val signer = readPoint65(signerPoint65) ?: return false
        val (r, s) = readDerSignature(derSignature) ?: return false
        if (isZero(r) || compare(r, N) >= 0 || isZero(s) || compare(s, N) >= 0) return false

        val e = reduceOnceModN(fromBytesBE(digest, 0))
        val w = modNInverse(s)
        val u1 = modNMul(e, w)
        val u2 = modNMul(r, w)
        val first = scalarMultiply(toBytesBE(u1), GX, GY)
        val second = toAffine(scalarMultiply(toBytesBE(u2), signer.first, signer.second))
        val sum = if (second == null) first else addMixed(first, second.first, second.second)
        val point = toAffine(sum) ?: return false
        return compare(reduceOnceModN(point.first), r) == 0
    }

    /**
     * The point multiply of the first pairing scheme, the same as `Libre3P256Android`: the scalar is
     * the whole seventy byte window, low byte first, **not** reduced, and every bit is walked.
     */
    fun scalarMultiplyWindow(scalarWindowLE: ByteArray, sensorPointXYBE: ByteArray): Libre3P256Window70 {
        if (scalarWindowLE.size < 70) {
            throw Libre3CryptoException("the scalar window must be at least 70 bytes, not ${scalarWindowLE.size}")
        }
        if (sensorPointXYBE.size < 64) {
            throw Libre3CryptoException("the sensor point must be at least 64 bytes, not ${sensorPointXYBE.size}")
        }
        val x = fromBytesBE(sensorPointXYBE, 0)
        val y = fromBytesBE(sensorPointXYBE, 32)
        if (!isOnCurve(x, y)) {
            throw Libre3CryptoException("the sensor point is not on the P-256 curve")
        }
        val scalarBE = scalarWindowLE.copyOfRange(0, 70).reversedArray()
        if (scalarBE.all { it.toInt() == 0 }) {
            throw Libre3CryptoException("the scalar of the first pairing window is zero")
        }
        val product = toAffine(scalarMultiply(scalarBE, x, y))
            ?: throw Libre3CryptoException("the point multiply of the first pairing ended at infinity")
        return Libre3P256Window70(window70(product.first), window70(product.second))
    }

    // ---------------------------------------------------------------------------------------------
    // Points.

    /** A point in Jacobian form. Z = 0 is the point at infinity. */
    private class Jacobian(val x: IntArray, val y: IntArray, val z: IntArray)

    private val INFINITY = Jacobian(ONE, ONE, ZERO)

    private fun isOnCurve(x: IntArray, y: IntArray): Boolean {
        if (compare(x, P) >= 0 || compare(y, P) >= 0) return false
        val left = fieldMul(y, y)
        val x3 = fieldMul(fieldMul(x, x), x)
        val threeX = fieldAdd(fieldAdd(x, x), x)
        val right = fieldAdd(fieldSub(x3, threeX), B)
        return compare(left, right) == 0
    }

    /** `0x04`, X, Y as a point on the curve, or null. */
    private fun readPoint65(point65: ByteArray): Pair<IntArray, IntArray>? {
        if (point65.size != 65 || point65[0].toInt() != 0x04) return null
        val x = fromBytesBE(point65, 1)
        val y = fromBytesBE(point65, 33)
        return if (isOnCurve(x, y)) Pair(x, y) else null
    }

    private fun point65(x: IntArray, y: IntArray): ByteArray = byteArrayOf(0x04) + toBytesBE(x) + toBytesBE(y)

    /** Double and add from the highest bit of [scalarBE], which may be any length. */
    private fun scalarMultiply(scalarBE: ByteArray, x: IntArray, y: IntArray): Jacobian {
        var result = INFINITY
        for (byte in scalarBE) {
            val value = byte.toInt() and 0xFF
            for (bit in 7 downTo 0) {
                result = double(result)
                if ((value shr bit) and 1 == 1) result = addMixed(result, x, y)
            }
        }
        return result
    }

    /** Doubling for a = -3 ("dbl-2001-b"). */
    private fun double(point: Jacobian): Jacobian {
        if (isZero(point.z) || isZero(point.y)) return INFINITY
        val delta = fieldMul(point.z, point.z)
        val gamma = fieldMul(point.y, point.y)
        val beta = fieldMul(point.x, gamma)
        val alphaBase = fieldMul(fieldSub(point.x, delta), fieldAdd(point.x, delta))
        val alpha = fieldAdd(fieldAdd(alphaBase, alphaBase), alphaBase)
        val beta4 = times2(times2(beta))
        val beta8 = times2(beta4)
        val x3 = fieldSub(fieldMul(alpha, alpha), beta8)
        val yPlusZ = fieldAdd(point.y, point.z)
        val z3 = fieldSub(fieldSub(fieldMul(yPlusZ, yPlusZ), gamma), delta)
        val gammaSquared8 = times2(times2(times2(fieldMul(gamma, gamma))))
        val y3 = fieldSub(fieldMul(alpha, fieldSub(beta4, x3)), gammaSquared8)
        return Jacobian(x3, y3, z3)
    }

    /** [point] plus the affine point (x2, y2). */
    private fun addMixed(point: Jacobian, x2: IntArray, y2: IntArray): Jacobian {
        if (isZero(point.z)) return Jacobian(x2, y2, ONE)
        val z1z1 = fieldMul(point.z, point.z)
        val u2 = fieldMul(x2, z1z1)
        val s2 = fieldMul(y2, fieldMul(point.z, z1z1))
        val h = fieldSub(u2, point.x)
        val r = fieldSub(s2, point.y)
        if (isZero(h)) return if (isZero(r)) double(point) else INFINITY
        val hh = fieldMul(h, h)
        val hhh = fieldMul(h, hh)
        val v = fieldMul(point.x, hh)
        val x3 = fieldSub(fieldSub(fieldMul(r, r), hhh), times2(v))
        val y3 = fieldSub(fieldMul(r, fieldSub(v, x3)), fieldMul(point.y, hhh))
        val z3 = fieldMul(point.z, h)
        return Jacobian(x3, y3, z3)
    }

    /** X and Y of a Jacobian point, or null for the point at infinity. */
    private fun toAffine(point: Jacobian): Pair<IntArray, IntArray>? {
        if (isZero(point.z)) return null
        val zInverse = fieldInverse(point.z)
        val zInverse2 = fieldMul(zInverse, zInverse)
        val zInverse3 = fieldMul(zInverse2, zInverse)
        return Pair(fieldMul(point.x, zInverse2), fieldMul(point.y, zInverse3))
    }

    // ---------------------------------------------------------------------------------------------
    // The field, modulo p.

    private fun fieldAdd(a: IntArray, b: IntArray): IntArray {
        val (sum, carry) = addRaw(a, b)
        return if (carry != 0 || compare(sum, P) >= 0) subRaw(sum, P).first else sum
    }

    private fun fieldSub(a: IntArray, b: IntArray): IntArray {
        val (difference, borrow) = subRaw(a, b)
        return if (borrow != 0) addRaw(difference, P).first else difference
    }

    private fun times2(a: IntArray): IntArray = fieldAdd(a, a)

    private fun fieldMul(a: IntArray, b: IntArray): IntArray = reduceP(multiplyRaw(a, b))

    /** a^(p-2), which is 1/a for a non zero a. */
    private fun fieldInverse(a: IntArray): IntArray = power(a, P_MINUS_2, ::fieldMul)

    /**
     * Reduces a 512 bit product modulo p with the fast method of FIPS 186-4, D.2.3:
     * r = s1 + 2 s2 + 2 s3 + s4 + s5 - s6 - s7 - s8 - s9. Each row below lists the source words of
     * one s, low word first; -1 is a zero word.
     */
    private fun reduceP(a: LongArray): IntArray {
        val accumulator = LongArray(WORDS)
        fun add(rows: IntArray, times: Long) {
            for (i in 0 until WORDS) {
                val index = rows[i]
                if (index >= 0) accumulator[i] += a[index] * times
            }
        }
        add(S1, 1)
        add(S2, 2)
        add(S3, 2)
        add(S4, 1)
        add(S5, 1)
        add(S6, -1)
        add(S7, -1)
        add(S8, -1)
        add(S9, -1)

        val words = LongArray(WORDS)
        var carry = 0L
        for (i in 0 until WORDS) {
            val total = accumulator[i] + carry
            words[i] = total and MASK
            // Arithmetic shift: a negative total gives a negative carry and a word in [0, 2^32).
            carry = total shr 32
        }
        // The value is carry * 2^256 + words. Bring the carry to 0 by adding or taking away p.
        while (carry > 0) carry -= subtractPInPlace(words)
        while (carry < 0) carry += addPInPlace(words)
        val result = IntArray(WORDS) { words[it].toInt() }
        return if (compare(result, P) >= 0) subRaw(result, P).first else result
    }

    /** words -= p, returns the borrow out (0 or 1). */
    private fun subtractPInPlace(words: LongArray): Long {
        var borrow = 0L
        for (i in 0 until WORDS) {
            val total = words[i] - (P[i].toLong() and MASK) - borrow
            words[i] = total and MASK
            borrow = if (total < 0) 1L else 0L
        }
        return borrow
    }

    /** words += p, returns the carry out (0 or 1). */
    private fun addPInPlace(words: LongArray): Long {
        var carry = 0L
        for (i in 0 until WORDS) {
            val total = words[i] + (P[i].toLong() and MASK) + carry
            words[i] = total and MASK
            carry = total ushr 32
        }
        return carry
    }

    private val S1 = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
    private val S2 = intArrayOf(-1, -1, -1, 11, 12, 13, 14, 15)
    private val S3 = intArrayOf(-1, -1, -1, 12, 13, 14, 15, -1)
    private val S4 = intArrayOf(8, 9, 10, -1, -1, -1, 14, 15)
    private val S5 = intArrayOf(9, 10, 11, 13, 14, 15, 13, 8)
    private val S6 = intArrayOf(11, 12, 13, -1, -1, -1, 8, 10)
    private val S7 = intArrayOf(12, 13, 14, 15, -1, -1, 9, 11)
    private val S8 = intArrayOf(13, 14, 15, 8, 9, 10, -1, 12)
    private val S9 = intArrayOf(14, 15, -1, 9, 10, 11, -1, 13)

    // ---------------------------------------------------------------------------------------------
    // Modulo n, for the signature check. Only a few steps per check, so a plain bit by bit
    // reduction is fast enough and easy to review.

    private fun reduceOnceModN(a: IntArray): IntArray = if (compare(a, N) >= 0) subRaw(a, N).first else a

    private fun modNMul(a: IntArray, b: IntArray): IntArray {
        val product = multiplyRaw(a, b)
        var remainder = IntArray(WORDS)
        for (bit in 511 downTo 0) {
            val incoming = ((product[bit / 32] ushr (bit % 32)) and 1L).toInt()
            val (shifted, carryOut) = shiftLeftOne(remainder, incoming)
            // A carry out means the true value is above 2^256 and so above n: take n away. The
            // subtraction wraps around 2^256, which gives exactly the right result.
            remainder = if (carryOut != 0 || compare(shifted, N) >= 0) subRaw(shifted, N).first else shifted
        }
        return remainder
    }

    private fun modNInverse(a: IntArray): IntArray = power(a, N_MINUS_2, ::modNMul)

    // ---------------------------------------------------------------------------------------------
    // Plain 256 bit numbers.

    private fun power(base: IntArray, exponent: IntArray, multiply: (IntArray, IntArray) -> IntArray): IntArray {
        var result = ONE
        for (bit in 255 downTo 0) {
            result = multiply(result, result)
            if ((exponent[bit / 32] ushr (bit % 32)) and 1 == 1) result = multiply(result, base)
        }
        return result
    }

    /** The full 512 bit product, sixteen words low first, each in [0, 2^32). */
    private fun multiplyRaw(a: IntArray, b: IntArray): LongArray {
        val result = LongArray(2 * WORDS)
        for (i in 0 until WORDS) {
            var carry = 0uL
            val ai = a[i].toUInt().toULong()
            for (j in 0 until WORDS) {
                val total = ai * b[j].toUInt().toULong() + result[i + j].toULong() + carry
                result[i + j] = (total and 0xFFFFFFFFuL).toLong()
                carry = total shr 32
            }
            result[i + WORDS] = carry.toLong()
        }
        return result
    }

    private fun addRaw(a: IntArray, b: IntArray): Pair<IntArray, Int> {
        val out = IntArray(WORDS)
        var carry = 0L
        for (i in 0 until WORDS) {
            val total = (a[i].toLong() and MASK) + (b[i].toLong() and MASK) + carry
            out[i] = total.toInt()
            carry = total ushr 32
        }
        return Pair(out, carry.toInt())
    }

    private fun subRaw(a: IntArray, b: IntArray): Pair<IntArray, Int> {
        val out = IntArray(WORDS)
        var borrow = 0L
        for (i in 0 until WORDS) {
            val total = (a[i].toLong() and MASK) - (b[i].toLong() and MASK) - borrow
            out[i] = total.toInt()
            borrow = if (total < 0) 1L else 0L
        }
        return Pair(out, borrow.toInt())
    }

    private fun shiftLeftOne(a: IntArray, incomingBit: Int): Pair<IntArray, Int> {
        val out = IntArray(WORDS)
        var carry = incomingBit
        for (i in 0 until WORDS) {
            out[i] = (a[i] shl 1) or carry
            carry = a[i] ushr 31
        }
        return Pair(out, carry)
    }

    /** -1, 0 or 1, comparing as unsigned numbers. */
    private fun compare(a: IntArray, b: IntArray): Int {
        for (i in WORDS - 1 downTo 0) {
            val x = a[i].toLong() and MASK
            val y = b[i].toLong() and MASK
            if (x != y) return if (x < y) -1 else 1
        }
        return 0
    }

    private fun isZero(a: IntArray): Boolean = a.all { it == 0 }

    private fun fromBytesBE(bytes: ByteArray, from: Int): IntArray = IntArray(WORDS) { i ->
        val base = from + 32 - 4 * (i + 1)
        ((bytes[base].toInt() and 0xFF) shl 24) or
            ((bytes[base + 1].toInt() and 0xFF) shl 16) or
            ((bytes[base + 2].toInt() and 0xFF) shl 8) or
            (bytes[base + 3].toInt() and 0xFF)
    }

    private fun toBytesBE(words: IntArray): ByteArray {
        val out = ByteArray(32)
        for (i in 0 until WORDS) {
            val base = 32 - 4 * (i + 1)
            out[base] = (words[i] ushr 24).toByte()
            out[base + 1] = (words[i] ushr 16).toByte()
            out[base + 2] = (words[i] ushr 8).toByte()
            out[base + 3] = words[i].toByte()
        }
        return out
    }

    /** The seventy byte window of one coordinate: thirty two bytes low first, then zeros. */
    private fun window70(words: IntArray): ByteArray {
        val out = ByteArray(70)
        toBytesBE(words).reversedArray().copyInto(out)
        return out
    }

    private fun fromHex(hex: String): IntArray {
        val bytes = ByteArray(32) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        return fromBytesBE(bytes, 0)
    }

    /** The last [size] bytes, zero padded on the left when shorter. */
    private fun ByteArray.takeLastPadded(size: Int): ByteArray =
        if (this.size >= size) copyOfRange(this.size - size, this.size) else ByteArray(size - this.size) + this

    /**
     * r and s of a DER signature `30 len 02 len r 02 len s`, or null when it cannot be read.
     * A leading zero byte, which DER adds to keep a number positive, is allowed.
     */
    private fun readDerSignature(der: ByteArray): Pair<IntArray, IntArray>? {
        if (der.size < 8 || der[0].toInt() != 0x30) return null
        val sequenceLength = der[1].toInt() and 0xFF
        if (sequenceLength + 2 != der.size) return null
        var position = 2
        fun readInteger(): IntArray? {
            if (position + 2 > der.size || der[position].toInt() != 0x02) return null
            val length = der[position + 1].toInt() and 0xFF
            position += 2
            if (length == 0 || position + length > der.size) return null
            var value = der.copyOfRange(position, position + length)
            position += length
            while (value.size > 1 && value[0].toInt() == 0) value = value.copyOfRange(1, value.size)
            if (value.size > 32) return null
            return fromBytesBE(value.takeLastPadded(32), 0)
        }
        val r = readInteger() ?: return null
        val s = readInteger() ?: return null
        return if (position == der.size) Pair(r, s) else null
    }
}
