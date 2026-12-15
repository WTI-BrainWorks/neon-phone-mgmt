package org.neonkiosk

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KioskConfigTest {
    private val pinHash = "pbkdf2-sha256\$200000\$CJUGiPHM5p1l9P03h5QPkg==\$rDYzpelmHcZ0Xg+/cxgF3bEnrFcoPc43CHEgCn65dlc="
    private val certA = "aa".repeat(32)
    private val shaB = "bb".repeat(32)
    private val shaC = "cc".repeat(32)

    private val qrText = """
        {
          "schema": 1,
          "pin_hash": "$pinHash",
          "neon_package": "com.example.neon",
          "neon_cert_sha256": "$certA",
          "config_url": "https://lab.example.edu/kiosk/remote.json",
          "config_token": "token-from-qr",
          "allow_adb": true,
          "allow_accounts": true,
          "user_wifi": true,
          "neon_apk": {"version_code": 100, "files": [{"url": "https://lab.example.edu/neon-100.apk", "sha256": "$shaB"}]},
          "wifi": [{"ssid": "QrNet", "security": "psk", "password": "qr-password"}],
          "updates": {"mode": "postpone", "freeze": [{"start": "01-15", "end": "04-10"}]},
          "supported_sdk_max": 36,
          "hide_packages": ["com.example.hidden"],
          "lock_task_extra_packages": ["com.example.extra"],
          "bounce_delay_s": 5,
          "relock_after_s": 300,
          "screen_off_timeout_s": 120
        }
    """.trimIndent()

    private fun qr() = JSONObject(qrText)

    @Test
    fun missingKeysUseDefaults() {
        val result = KioskConfig.merge(JSONObject("""{"schema": 1}"""), null)
        val expected = KioskConfig()
        assertEquals(expected, result.config)
        assertTrue(result.notes.isEmpty())

        assertNull(expected.pinHash)
        assertEquals("com.pupillabs.neoncomp", expected.neonPackage)
        assertNull(expected.neonCertSha256)
        assertNull(expected.configUrl)
        assertNull(expected.configToken)
        assertFalse(expected.allowAdb)
        assertFalse(expected.allowAccounts)
        assertFalse(expected.userWifi)
        assertNull(expected.neonApk)
        assertNull(expected.dpcApk)
        assertTrue(expected.wifi.isEmpty())
        assertEquals(UpdatePolicy("postpone", emptyList()), expected.updates)
        assertEquals(37, expected.supportedSdkMax)
        assertTrue(expected.hidePackages.isEmpty())
        assertTrue(expected.lockTaskExtraPackages.isEmpty())
        assertEquals(3, expected.bounceDelayS)
        assertEquals(600, expected.relockAfterS)
        assertEquals(600, expected.screenOffTimeoutS)
        assertNull(expected.qrProblem)
        assertFalse(expected.remoteActive)
    }

    @Test
    fun missingSchemaIsSchemaOne() {
        val result = KioskConfig.merge(JSONObject("""{"bounce_delay_s": 7}"""), null)
        assertNull(result.config.qrProblem)
        assertEquals(7, result.config.bounceDelayS)
    }

    @Test
    fun qrConfigIsParsed() {
        val result = KioskConfig.merge(qr(), null)
        val c = result.config
        assertTrue(result.notes.toString(), result.notes.isEmpty())
        assertEquals(pinHash, c.pinHash)
        assertEquals("com.example.neon", c.neonPackage)
        assertEquals(certA, c.neonCertSha256)
        assertEquals("https://lab.example.edu/kiosk/remote.json", c.configUrl)
        assertEquals("token-from-qr", c.configToken)
        assertTrue(c.allowAdb)
        assertTrue(c.allowAccounts)
        assertTrue(c.userWifi)
        assertEquals(ApkSpec(100, listOf(ApkFile("https://lab.example.edu/neon-100.apk", shaB))), c.neonApk)
        assertNull(c.dpcApk)
        assertEquals(listOf(WifiNetwork("QrNet", "psk", password = "qr-password")), c.wifi)
        assertEquals(UpdatePolicy("postpone", listOf(FreezeWindow("01-15", "04-10"))), c.updates)
        assertEquals(36, c.supportedSdkMax)
        assertEquals(listOf("com.example.hidden"), c.hidePackages)
        assertEquals(listOf("com.example.extra"), c.lockTaskExtraPackages)
        assertEquals(5, c.bounceDelayS)
        assertEquals(300, c.relockAfterS)
        assertEquals(120, c.screenOffTimeoutS)
        assertFalse(c.remoteActive)
    }

    @Test
    fun noQrConfigGivesDefaultsAndIgnoresRemote() {
        val remote = JSONObject("""{"schema": 1, "bounce_delay_s": 9}""")
        val result = KioskConfig.merge(null, remote)
        assertEquals(3, result.config.bounceDelayS)
        assertNotNull(result.config.qrProblem)
        assertFalse(result.config.remoteActive)
    }

    @Test
    fun unsupportedQrSchemaGivesDefaultsAndMessage() {
        val bad = qr().put("schema", 2)
        val remote = JSONObject("""{"schema": 1, "bounce_delay_s": 9}""")
        val result = KioskConfig.merge(bad, remote)
        assertEquals("Config schema 2 is not supported", result.config.qrProblem)
        assertEquals(KioskConfig(qrProblem = "Config schema 2 is not supported"), result.config)
    }

    @Test
    fun remoteReplacesEachReplaceableKey() {
        val remote = JSONObject(
            """
            {
              "schema": 1,
              "neon_apk": {"version_code": 200, "files": [{"url": "https://lab.example.edu/neon-200.apk", "sha256": "$shaC"}]},
              "dpc_apk": {"version_code": 42, "files": [{"url": "https://lab.example.edu/dpc-42.apk", "sha256": "$shaB"}]},
              "wifi": [{"ssid": "RemoteNet", "security": "open"}],
              "updates": {"mode": "none"},
              "supported_sdk_max": 38,
              "hide_packages": [],
              "lock_task_extra_packages": ["com.example.other"],
              "bounce_delay_s": 10,
              "relock_after_s": 900,
              "screen_off_timeout_s": 60
            }
            """.trimIndent(),
        )
        val result = KioskConfig.merge(qr(), remote)
        val c = result.config
        assertTrue(result.notes.toString(), result.notes.isEmpty())
        assertTrue(c.remoteActive)
        assertEquals(ApkSpec(200, listOf(ApkFile("https://lab.example.edu/neon-200.apk", shaC))), c.neonApk)
        assertEquals(ApkSpec(42, listOf(ApkFile("https://lab.example.edu/dpc-42.apk", shaB))), c.dpcApk)
        assertEquals(listOf(WifiNetwork("RemoteNet", "open")), c.wifi)
        assertEquals(UpdatePolicy("none", emptyList()), c.updates)
        assertEquals(38, c.supportedSdkMax)
        assertTrue(c.hidePackages.isEmpty())
        assertEquals(listOf("com.example.other"), c.lockTaskExtraPackages)
        assertEquals(10, c.bounceDelayS)
        assertEquals(900, c.relockAfterS)
        assertEquals(60, c.screenOffTimeoutS)
        // The QR-only keys keep their QR values.
        assertEquals(pinHash, c.pinHash)
        assertEquals("com.example.neon", c.neonPackage)
    }

    @Test
    fun remoteCannotReplaceQrOnlyKeys() {
        val otherHash = "pbkdf2-sha256\$1\$AAAAAAAAAAAAAAAAAAAAAA==\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        assertTrue(Pin.isValidHash(otherHash))
        val remote = JSONObject(
            """
            {
              "schema": 1,
              "pin_hash": "$otherHash",
              "neon_package": "com.attacker.app",
              "neon_cert_sha256": "$shaC",
              "config_url": "https://attacker.example.com/remote.json",
              "config_token": "token-from-remote",
              "allow_adb": false,
              "allow_accounts": false,
              "user_wifi": false,
              "bounce_delay_s": 8
            }
            """.trimIndent(),
        )
        val result = KioskConfig.merge(qr(), remote)
        val c = result.config
        assertEquals(pinHash, c.pinHash)
        assertEquals("com.example.neon", c.neonPackage)
        assertEquals(certA, c.neonCertSha256)
        assertEquals("https://lab.example.edu/kiosk/remote.json", c.configUrl)
        assertEquals("token-from-qr", c.configToken)
        assertTrue(c.allowAdb)
        assertTrue(c.allowAccounts)
        assertTrue(c.userWifi)
        // The replaceable key in the same file is still applied.
        assertEquals(8, c.bounceDelayS)
        for (key in KioskConfig.QR_ONLY_KEYS) {
            assertTrue("note for $key", result.notes.any { it.contains("QR-only key '$key' ignored") })
        }
    }

    @Test
    fun remoteCannotTurnOnUserWifi() {
        val qr = JSONObject("""{"schema": 1}""")
        val remote = """{"schema": 1, "user_wifi": true}"""
        val result = KioskConfig.merge(qr, JSONObject(remote))
        assertFalse(result.config.userWifi)
        assertTrue(result.notes.any { it.contains("QR-only key 'user_wifi' ignored") })
        val check = KioskConfig.checkRemote(remote)
        assertTrue(check.ok)
        assertTrue(check.notes.any { it.contains("QR-only key 'user_wifi' ignored") })
    }

    @Test
    fun qrOnlyAndRemoteKeySetsCoverTheSchema() {
        assertTrue((KioskConfig.QR_ONLY_KEYS intersect KioskConfig.REMOTE_KEYS).isEmpty())
        assertEquals(8, KioskConfig.QR_ONLY_KEYS.size)
        assertEquals(10, KioskConfig.REMOTE_KEYS.size)
    }

    @Test
    fun unknownKeysAreIgnoredAndNoted() {
        val result = KioskConfig.merge(
            qr().put("future_qr_key", 1),
            JSONObject("""{"schema": 1, "future_remote_key": true}"""),
        )
        assertEquals(5, result.config.bounceDelayS)
        assertTrue(result.notes.any { it.contains("QR config: unknown key 'future_qr_key'") })
        assertTrue(result.notes.any { it.contains("Remote config: unknown key 'future_remote_key'") })
    }

    @Test
    fun removedRemoteKeyFallsBackToQrValue() {
        val with = KioskConfig.merge(qr(), JSONObject("""{"schema": 1, "bounce_delay_s": 10, "relock_after_s": 900}"""))
        assertEquals(10, with.config.bounceDelayS)
        assertEquals(900, with.config.relockAfterS)
        val without = KioskConfig.merge(qr(), JSONObject("""{"schema": 1, "relock_after_s": 900}"""))
        assertEquals(5, without.config.bounceDelayS)
        assertEquals(900, without.config.relockAfterS)
    }

    @Test
    fun mergeDoesNotChangeItsInputs() {
        val qr = qr()
        val before = qr.toString()
        KioskConfig.merge(qr, JSONObject("""{"schema": 1, "bounce_delay_s": 10}"""))
        assertEquals(before, qr.toString())
    }

    @Test
    fun objectsAndArraysAreReplacedAsAUnit() {
        // No deep merge: the remote "updates" has no freeze, so the QR freeze is gone.
        val remote = JSONObject(
            """{"schema": 1, "updates": {"mode": "postpone"}, "wifi": [{"ssid": "Only", "security": "open"}]}""",
        )
        val c = KioskConfig.merge(qr(), remote).config
        assertEquals(UpdatePolicy("postpone", emptyList()), c.updates)
        assertEquals(listOf(WifiNetwork("Only", "open")), c.wifi)
    }

    @Test
    fun remoteNullValueGivesTheDefault() {
        val c = KioskConfig.merge(qr(), JSONObject("""{"schema": 1, "neon_apk": null, "bounce_delay_s": null}""")).config
        assertNull(c.neonApk)
        assertEquals(3, c.bounceDelayS)
    }

    @Test
    fun remoteWithUnsupportedSchemaIsIgnoredInMerge() {
        val result = KioskConfig.merge(qr(), JSONObject("""{"schema": 2, "bounce_delay_s": 10}"""))
        assertEquals(5, result.config.bounceDelayS)
        assertFalse(result.config.remoteActive)
        assertTrue(result.notes.any { it.contains("schema 2 is not supported") })
    }

    @Test
    fun checkRemoteRejectsBadFiles() {
        assertFalse(KioskConfig.checkRemote("not json").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "bounce_delay_s": 10""").ok)
        assertFalse(KioskConfig.checkRemote("[]").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 2, "bounce_delay_s": 10}""").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": "1"}""").ok)
        // A bad value rejects the file as a whole.
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "bounce_delay_s": 0}""").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "bounce_delay_s": "10"}""").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "wifi": [{"ssid": "A", "security": "psk"}]}""").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "wifi": [{"ssid": "A", "security": "wep"}]}""").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "updates": {"mode": "windowed"}}""").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "updates": {"freeze": [{"start": "13-01", "end": "01-10"}]}}""").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "updates": {"freeze": [{"start": "02-30", "end": "03-10"}]}}""").ok)
        assertFalse(KioskConfig.checkRemote("""{"schema": 1, "neon_apk": {"version_code": 5, "files": []}}""").ok)
        assertFalse(
            KioskConfig.checkRemote(
                """{"schema": 1, "neon_apk": {"version_code": 5, "files": [{"url": "https://x.example/a.apk", "sha256": "abc"}]}}""",
            ).ok,
        )
    }

    @Test
    fun checkRemoteAcceptsGoodFilesAndNotesIgnoredKeys() {
        assertTrue(KioskConfig.checkRemote("{}").ok)
        assertTrue(KioskConfig.checkRemote("""{"schema": 1, "bounce_delay_s": 10}""").ok)
        // QR-only keys are ignored, not an error, also with a value that would be bad.
        val check = KioskConfig.checkRemote("""{"schema": 1, "pin_hash": "x", "allow_adb": true, "extra": 1}""")
        assertTrue(check.ok)
        assertEquals(3, check.notes.size)
    }

    @Test
    fun badQrValuesGetDefaultsAndNotes() {
        val bad = JSONObject(
            """
            {
              "schema": 1,
              "pin_hash": "1234",
              "allow_adb": "yes",
              "bounce_delay_s": 0,
              "relock_after_s": 5,
              "screen_off_timeout_s": 1.5,
              "neon_apk": {"version_code": 0, "files": [{"url": "https://x.example/a.apk", "sha256": "$shaB"}]},
              "wifi": [
                {"ssid": "Good", "security": "open"},
                {"ssid": "NoPassword", "security": "psk"},
                {"ssid": "Good", "security": "open"}
              ]
            }
            """.trimIndent(),
        )
        val result = KioskConfig.merge(bad, null)
        val c = result.config
        assertNull(c.pinHash)
        assertFalse(c.allowAdb)
        assertEquals(3, c.bounceDelayS)
        assertEquals(600, c.relockAfterS)
        assertEquals(600, c.screenOffTimeoutS)
        assertNull(c.neonApk)
        assertEquals(listOf(WifiNetwork("Good", "open")), c.wifi)
        assertEquals(8, result.notes.size)
    }

    @Test
    fun eapNetworkIsParsed() {
        val remote = JSONObject(
            """
            {"wifi": [{"ssid": "eduroam", "security": "EAP", "eap": "PEAP", "phase2": "MSCHAPV2",
              "identity": "device@example.edu", "anonymous_identity": "anonymous@example.edu",
              "password": "secret", "domain": "radius.example.edu", "ca_pem": "-----BEGIN CERTIFICATE-----"}]}
            """.trimIndent(),
        )
        val c = KioskConfig.merge(qr(), remote).config
        assertEquals(
            listOf(
                WifiNetwork(
                    ssid = "eduroam", security = "eap", password = "secret", eap = "peap", phase2 = "mschapv2",
                    identity = "device@example.edu", anonymousIdentity = "anonymous@example.edu",
                    domain = "radius.example.edu", caPem = "-----BEGIN CERTIFICATE-----",
                ),
            ),
            c.wifi,
        )
    }

    @Test
    fun certificateDigestIsNormalized() {
        val colons = "AB:".repeat(31) + "AB"
        val c = KioskConfig.merge(JSONObject().put("neon_cert_sha256", colons), null).config
        assertEquals("ab".repeat(32), c.neonCertSha256)
    }

    @Test
    fun wifiHashDependsOnContentAndNotOnSequence() {
        val a = WifiNetwork("A", "psk", password = "password-a")
        val b = WifiNetwork("B", "open")
        assertEquals(KioskConfig.wifiSha256(listOf(a, b)), KioskConfig.wifiSha256(listOf(b, a)))
        assertNotEquals(KioskConfig.wifiSha256(listOf(a, b)), KioskConfig.wifiSha256(listOf(a)))
        assertNotEquals(
            KioskConfig.wifiSha256(listOf(a)),
            KioskConfig.wifiSha256(listOf(a.copy(password = "password-b"))),
        )
        assertEquals("[]", KioskConfig.canonicalWifiJson(emptyList()))
        assertEquals(
            """[{"password":"a\"b\\c","security":"psk","ssid":"A"}]""",
            KioskConfig.canonicalWifiJson(listOf(WifiNetwork("A", "psk", password = "a\"b\\c"))),
        )
    }

    // The example files are the template for each lab config. They must agree
    // with the parser. Gradle runs unit tests with the module directory as the
    // working directory.
    @Test
    fun exampleQrConfigHasNoProblems() {
        val result = KioskConfig.merge(JSONObject(File("../config/kiosk.example.json").readText()), null)
        assertTrue(result.notes.toString(), result.notes.isEmpty())
        assertNull(result.config.qrProblem)
        assertNotNull(result.config.pinHash)
        assertNotNull(result.config.neonApk)
        assertFalse(result.config.userWifi)
        assertEquals(1, result.config.wifi.size)
    }

    @Test
    fun exampleRemoteConfigIsAccepted() {
        val text = File("../config/remote.example.json").readText()
        val check = KioskConfig.checkRemote(text)
        assertTrue(check.error, check.ok)
        assertTrue(check.notes.toString(), check.notes.isEmpty())
        val c = KioskConfig.merge(qr(), JSONObject(text)).config
        assertEquals(3, c.wifi.size)
        assertEquals(42L, c.dpcApk?.versionCode)
        assertEquals(listOf(FreezeWindow("01-15", "04-10")), c.updates.freeze)
    }
}
