package org.neonkiosk

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Admin PIN hashing. The stored format is
 * `pbkdf2-sha256$<iterations>$<salt b64>$<hash b64>`, which `tools/kioskqr.py
 * hash-pin` also writes.
 *
 * This file uses only JDK classes (java.util.Base64, not android.util.Base64),
 * so that the local JVM unit tests can run it.
 */
object Pin {
    const val SCHEME = "pbkdf2-sha256"
    const val ITERATIONS = 200_000
    const val SALT_BYTES = 16
    const val HASH_BYTES = 32
    const val MIN_DIGITS = 4
    const val MAX_DIGITS = 16

    // A hash comes from the QR code, which is trusted. The bound only stops a
    // typo from freezing the verify thread for minutes.
    private const val MAX_ITERATIONS = 10_000_000

    const val LOCKOUT_THRESHOLD = 5
    private const val LOCKOUT_BASE_MS = 30_000L
    private const val LOCKOUT_MAX_MS = 3_600_000L

    private class Parsed(val iterations: Int, val salt: ByteArray, val hash: ByteArray)

    /** The tool and the "Change PIN" screen accept the same PINs. */
    fun isAcceptablePin(pin: String): Boolean =
        pin.length in MIN_DIGITS..MAX_DIGITS && pin.all { it in '0'..'9' }

    fun isValidHash(stored: String?): Boolean = parse(stored) != null

    /** Slow (PBKDF2). Call it off the main thread. */
    fun hash(pin: String, salt: ByteArray = newSalt(), iterations: Int = ITERATIONS): String {
        val encoder = Base64.getEncoder()
        val derived = derive(pin, salt, iterations, HASH_BYTES)
        return listOf(SCHEME, iterations, encoder.encodeToString(salt), encoder.encodeToString(derived))
            .joinToString("$")
    }

    /** Slow (PBKDF2). Call it off the main thread. */
    fun verify(pin: String, stored: String?): Boolean {
        val parsed = parse(stored) ?: return false
        val derived = derive(pin, parsed.salt, parsed.iterations, parsed.hash.size)
        // Constant-time: the comparison must not leak how many bytes match.
        return MessageDigest.isEqual(derived, parsed.hash)
    }

    /**
     * Lockout after [failures] consecutive wrong PINs: none below 5, then
     * 30 s x 2^(n-5), with a maximum of 1 h.
     */
    fun lockoutMs(failures: Int): Long {
        if (failures < LOCKOUT_THRESHOLD) return 0
        // 30 s << 7 is already above 1 h. The clamp also prevents a shift overflow.
        val doublings = (failures - LOCKOUT_THRESHOLD).coerceAtMost(7)
        return (LOCKOUT_BASE_MS shl doublings).coerceAtMost(LOCKOUT_MAX_MS)
    }

    private fun newSalt(): ByteArray = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }

    private fun parse(stored: String?): Parsed? {
        val parts = stored?.split('$') ?: return null
        if (parts.size != 4 || parts[0] != SCHEME) return null
        val iterations = parts[1].toIntOrNull() ?: return null
        if (iterations !in 1..MAX_ITERATIONS) return null
        return try {
            val decoder = Base64.getDecoder()
            val salt = decoder.decode(parts[2])
            val hash = decoder.decode(parts[3])
            if (salt.size != SALT_BYTES || hash.size != HASH_BYTES) null else Parsed(iterations, salt, hash)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun derive(pin: String, salt: ByteArray, iterations: Int, bytes: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, bytes * 8)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
