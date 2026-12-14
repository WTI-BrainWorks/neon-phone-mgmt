package org.neonkiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinTest {
    // Made with: printf '2468\n2468\n' | uv run tools/kioskqr.py hash-pin
    // It proves that Pin.kt and Python hashlib.pbkdf2_hmac agree on the format.
    private val pythonVector =
        "pbkdf2-sha256\$200000\$CJUGiPHM5p1l9P03h5QPkg==\$rDYzpelmHcZ0Xg+/cxgF3bEnrFcoPc43CHEgCn65dlc="

    @Test
    fun verifiesHashFromPythonTool() {
        assertTrue(Pin.verify("2468", pythonVector))
    }

    @Test
    fun rejectsWrongPin() {
        assertFalse(Pin.verify("2469", pythonVector))
        assertFalse(Pin.verify("", pythonVector))
        assertFalse(Pin.verify("02468", pythonVector))
    }

    @Test
    fun hashRoundTrip() {
        val stored = Pin.hash("13579")
        assertTrue(Pin.isValidHash(stored))
        assertTrue(stored.startsWith("pbkdf2-sha256\$200000\$"))
        assertTrue(Pin.verify("13579", stored))
        assertFalse(Pin.verify("13570", stored))
    }

    @Test
    fun hashUsesNewSaltEachTime() {
        assertNotEquals(Pin.hash("13579", iterations = 1000), Pin.hash("13579", iterations = 1000))
    }

    @Test
    fun hashWithFixedSaltMatchesPythonVector() {
        val salt = java.util.Base64.getDecoder().decode("CJUGiPHM5p1l9P03h5QPkg==")
        assertEquals(pythonVector, Pin.hash("2468", salt))
    }

    @Test
    fun rejectsMalformedHashes() {
        val bad = listOf(
            null,
            "",
            "2468",
            "pbkdf2-sha1\$200000\$CJUGiPHM5p1l9P03h5QPkg==\$rDYzpelmHcZ0Xg+/cxgF3bEnrFcoPc43CHEgCn65dlc=",
            "pbkdf2-sha256\$0\$CJUGiPHM5p1l9P03h5QPkg==\$rDYzpelmHcZ0Xg+/cxgF3bEnrFcoPc43CHEgCn65dlc=",
            "pbkdf2-sha256\$abc\$CJUGiPHM5p1l9P03h5QPkg==\$rDYzpelmHcZ0Xg+/cxgF3bEnrFcoPc43CHEgCn65dlc=",
            "pbkdf2-sha256\$200000\$CJUGiPHM5p1l9P03h5QPkg==",
            "pbkdf2-sha256\$200000\$AAAA\$rDYzpelmHcZ0Xg+/cxgF3bEnrFcoPc43CHEgCn65dlc=",
            "pbkdf2-sha256\$200000\$CJUGiPHM5p1l9P03h5QPkg==\$AAAA",
            "pbkdf2-sha256\$200000\$not base64!\$rDYzpelmHcZ0Xg+/cxgF3bEnrFcoPc43CHEgCn65dlc=",
        )
        for (stored in bad) {
            assertFalse("isValidHash($stored)", Pin.isValidHash(stored))
            assertFalse("verify($stored)", Pin.verify("2468", stored))
        }
    }

    @Test
    fun acceptablePins() {
        assertTrue(Pin.isAcceptablePin("1234"))
        assertTrue(Pin.isAcceptablePin("1234567890123456"))
        assertFalse(Pin.isAcceptablePin("123"))
        assertFalse(Pin.isAcceptablePin("12345678901234567"))
        assertFalse(Pin.isAcceptablePin("12a4"))
        assertFalse(Pin.isAcceptablePin("12 4"))
    }

    @Test
    fun lockoutDoublesFromFiveFailuresToOneHour() {
        assertEquals(0L, Pin.lockoutMs(0))
        assertEquals(0L, Pin.lockoutMs(4))
        assertEquals(30_000L, Pin.lockoutMs(5))
        assertEquals(60_000L, Pin.lockoutMs(6))
        assertEquals(120_000L, Pin.lockoutMs(7))
        assertEquals(1_920_000L, Pin.lockoutMs(11))
        assertEquals(3_600_000L, Pin.lockoutMs(12))
        assertEquals(3_600_000L, Pin.lockoutMs(1000))
        assertEquals(3_600_000L, Pin.lockoutMs(Int.MAX_VALUE))
    }
}
