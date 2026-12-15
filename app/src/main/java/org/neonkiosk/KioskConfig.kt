package org.neonkiosk

import android.content.Context
import android.content.SharedPreferences
import android.os.PersistableBundle
import android.util.Log
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.MonthDay
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class ApkFile(val url: String, val sha256: String)

/** A pinned APK set. The first entry of [files] must be the base APK. */
data class ApkSpec(val versionCode: Long, val files: List<ApkFile>)

data class WifiNetwork(
    val ssid: String,
    val security: String,
    val password: String? = null,
    val eap: String? = null,
    val phase2: String? = null,
    val identity: String? = null,
    val anonymousIdentity: String? = null,
    val domain: String? = null,
    val caPem: String? = null,
)

/** One freeze period. [start] and [end] are MM-DD. */
data class FreezeWindow(val start: String, val end: String)

data class UpdatePolicy(
    val mode: String = MODE_POSTPONE,
    val freeze: List<FreezeWindow> = emptyList(),
) {
    companion object {
        const val MODE_POSTPONE = "postpone"
        const val MODE_NONE = "none"
    }
}

/** The names of all SharedPreferences keys, in one place. */
object PrefKeys {
    const val FILE = "kiosk"
    const val CONFIG_QR_JSON = "config_qr_json"
    const val CONFIG_REMOTE_JSON = "config_remote_json"
    const val CONFIG_FETCH_BOOT_COUNT = "config_fetch_boot_count"
    const val CONFIG_FETCH_WALL_MS = "config_fetch_wall_ms"
    const val CONFIG_FETCH_ERROR = "config_fetch_error"
    const val PIN_HASH_LOCAL = "pin_hash_local"
    const val PIN_FAILURES = "pin_failures"
    const val LOCKOUT_BOOT_COUNT = "lockout_boot_count"
    const val LOCKOUT_UNTIL_ELAPSED_MS = "lockout_until_elapsed_ms"
    const val NEON_LAUNCHED_BOOT_COUNT = "neon_launched_boot_count"
    const val PAUSE_BOOT_COUNT = "pause_boot_count"
    const val PAUSE_DEADLINE_ELAPSED_MS = "pause_deadline_elapsed_ms"
    const val WIFI_APPLIED_SHA256 = "wifi_applied_sha256"
    const val WIFI_USER_NETWORKS = "wifi_user_networks"
    const val HIDDEN_APPLIED = "hidden_applied"
    const val INSTALL_RESULT_PREFIX = "install_result_"
}

fun Context.kioskPrefs(): SharedPreferences =
    applicationContext.getSharedPreferences(PrefKeys.FILE, Context.MODE_PRIVATE)

/**
 * The effective config: the QR config with the remote-replaceable keys replaced
 * by the remote config.
 *
 * [merge], [checkRemote] and the parsing below use only `org.json` and JDK
 * classes and do not write to the Android log, so that local JVM unit tests can
 * run them. The callers write the returned notes to the log.
 */
data class KioskConfig(
    val pinHash: String? = null,
    val neonPackage: String = DEFAULT_NEON_PACKAGE,
    val neonCertSha256: String? = null,
    val configUrl: String? = null,
    val configToken: String? = null,
    val allowAdb: Boolean = false,
    val allowAccounts: Boolean = false,
    val userWifi: Boolean = false,
    val neonApk: ApkSpec? = null,
    val dpcApk: ApkSpec? = null,
    val wifi: List<WifiNetwork> = emptyList(),
    val updates: UpdatePolicy = UpdatePolicy(),
    val supportedSdkMax: Int = DEFAULT_SUPPORTED_SDK_MAX,
    val hidePackages: List<String> = emptyList(),
    val lockTaskExtraPackages: List<String> = emptyList(),
    val bounceDelayS: Int = DEFAULT_BOUNCE_DELAY_S,
    val relockAfterS: Int = DEFAULT_RELOCK_AFTER_S,
    val screenOffTimeoutS: Int = DEFAULT_SCREEN_OFF_TIMEOUT_S,
    /** Not a config key. Text for the kiosk screen when the QR config cannot be used. */
    val qrProblem: String? = null,
    /** Not a config key. True when a stored remote config is part of this config. */
    val remoteActive: Boolean = false,
) {
    /** The result of [merge]. The caller writes [notes] to the log. */
    class MergeResult(val config: KioskConfig, val notes: List<String>)

    /** The result of [checkRemote]. [error] is null when the remote config is acceptable. */
    class RemoteCheck(val error: String?, val notes: List<String>) {
        val ok: Boolean get() = error == null
    }

    companion object {
        private const val TAG = "KioskConfig"

        const val SCHEMA = 1
        const val DEFAULT_NEON_PACKAGE = "com.pupillabs.neoncomp"
        const val DEFAULT_SUPPORTED_SDK_MAX = 37
        const val DEFAULT_BOUNCE_DELAY_S = 3
        const val DEFAULT_RELOCK_AFTER_S = 600
        const val DEFAULT_SCREEN_OFF_TIMEOUT_S = 600

        // A bounce delay of 0 would leave no time for the long-press that opens
        // admin mode. A relock time near 0 would make admin mode unusable.
        val BOUNCE_DELAY_RANGE = 1..60
        val RELOCK_AFTER_RANGE = 30..86_400
        val SCREEN_OFF_TIMEOUT_RANGE = 15..86_400

        /** The key under which the provisioning admin extras carry the config string. */
        const val EXTRAS_KEY = "config"

        const val KEY_SCHEMA = "schema"

        /**
         * Keys that only the QR code can set. They are the trust decisions: who
         * can open admin mode, what the phone installs as Neon, where the remote
         * config comes from, whether adb and accounts are permitted, and whether
         * a person without the PIN can add Wi-Fi networks.
         */
        val QR_ONLY_KEYS: Set<String> = setOf(
            "pin_hash", "neon_package", "neon_cert_sha256", "config_url", "config_token",
            "allow_adb", "allow_accounts", "user_wifi",
        )

        val REMOTE_KEYS: Set<String> = setOf(
            "neon_apk", "dpc_apk", "wifi", "updates", "supported_sdk_max", "hide_packages",
            "lock_task_extra_packages", "bounce_delay_s", "relock_after_s", "screen_off_timeout_s",
        )

        private val HEX_64 = Regex("[0-9a-f]{64}")
        private val MM_DD = Regex("\\d{2}-\\d{2}")

        /**
         * Applies the merge rules. The result always starts from [qr], so a key
         * that disappears from the remote file goes back to its QR value. There
         * is no deep merge: a remote value replaces the QR value as a unit.
         */
        fun merge(qr: JSONObject?, remote: JSONObject?): MergeResult {
            val notes = ArrayList<String>()
            if (qr == null) {
                // Without a QR config there is no config_url, so a remote config
                // cannot belong to this state.
                return MergeResult(KioskConfig(qrProblem = "No config is stored. The defaults are active"), notes)
            }
            val qrSchema = schemaOf(qr)
            if (qrSchema != SCHEMA) {
                notes += "QR config: schema ${describeSchema(qr)} is not supported, the defaults are active"
                return MergeResult(KioskConfig(qrProblem = "Config schema ${describeSchema(qr)} is not supported"), notes)
            }

            val merged = JSONObject()
            for (key in qr.keys()) {
                when (key) {
                    KEY_SCHEMA -> Unit
                    in QR_ONLY_KEYS, in REMOTE_KEYS -> merged.put(key, qr.get(key))
                    else -> notes += "QR config: unknown key '$key' ignored"
                }
            }

            var remoteActive = false
            if (remote != null) {
                if (schemaOf(remote) != SCHEMA) {
                    notes += "Remote config: schema ${describeSchema(remote)} is not supported, remote config ignored"
                } else {
                    remoteActive = true
                    for (key in remote.keys()) {
                        when (key) {
                            KEY_SCHEMA -> Unit
                            in REMOTE_KEYS -> merged.put(key, remote.get(key))
                            in QR_ONLY_KEYS -> notes += "Remote config: QR-only key '$key' ignored"
                            else -> notes += "Remote config: unknown key '$key' ignored"
                        }
                    }
                }
            }

            val problems = ArrayList<String>()
            val config = parse(merged, problems).copy(remoteActive = remoteActive)
            problems.mapTo(notes) { "Config: $it" }
            return MergeResult(config, notes)
        }

        /**
         * Decides if a fetched remote config can replace the stored one. A file
         * with a bad value is rejected as a whole. A partial apply could, for
         * example, remove the Wi-Fi network that the phone needs to fetch the
         * corrected file.
         */
        fun checkRemote(text: String): RemoteCheck {
            val json = try {
                JSONObject(text)
            } catch (e: JSONException) {
                return RemoteCheck("Remote config is not valid JSON: ${e.message}", emptyList())
            }
            if (schemaOf(json) != SCHEMA) {
                return RemoteCheck("Remote config schema ${describeSchema(json)} is not supported", emptyList())
            }
            val notes = ArrayList<String>()
            val replaceable = JSONObject()
            for (key in json.keys()) {
                when (key) {
                    KEY_SCHEMA -> Unit
                    in REMOTE_KEYS -> replaceable.put(key, json.get(key))
                    in QR_ONLY_KEYS -> notes += "Remote config: QR-only key '$key' ignored"
                    else -> notes += "Remote config: unknown key '$key' ignored"
                }
            }
            val problems = ArrayList<String>()
            parse(replaceable, problems)
            if (problems.isNotEmpty()) {
                return RemoteCheck("Remote config has invalid values: ${problems.joinToString("; ")}", notes)
            }
            return RemoteCheck(null, notes)
        }

        /** SHA-256 (hex) of the canonical form of [wifi]. See [canonicalWifiJson]. */
        fun wifiSha256(wifi: List<WifiNetwork>): String =
            MessageDigest.getInstance("SHA-256")
                .digest(canonicalWifiJson(wifi).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /**
         * A JSON form that depends only on the content of [wifi]: networks sorted
         * by SSID, keys in a fixed sequence, absent values left out. The sequence
         * of the networks in the config file has no effect on the phone, so it
         * must not cause a new Wi-Fi apply.
         */
        fun canonicalWifiJson(wifi: List<WifiNetwork>): String {
            val out = StringBuilder("[")
            wifi.sortedBy { it.ssid }.forEachIndexed { index, n ->
                if (index > 0) out.append(',')
                out.append('{')
                var first = true
                fun field(name: String, value: String?) {
                    if (value == null) return
                    if (!first) out.append(',')
                    first = false
                    appendJsonString(out, name)
                    out.append(':')
                    appendJsonString(out, value)
                }
                field("anonymous_identity", n.anonymousIdentity)
                field("ca_pem", n.caPem)
                field("domain", n.domain)
                field("eap", n.eap)
                field("identity", n.identity)
                field("password", n.password)
                field("phase2", n.phase2)
                field("security", n.security)
                field("ssid", n.ssid)
                out.append('}')
            }
            return out.append(']').toString()
        }

        // ---- Storage (Android) ----

        @Volatile
        private var cached: KioskConfig? = null

        /** The effective config. Cached until the next save, because HomeActivity asks for it often. */
        fun load(ctx: Context): KioskConfig {
            cached?.let { return it }
            val prefs = ctx.kioskPrefs()
            val qr = parseStored(prefs.getString(PrefKeys.CONFIG_QR_JSON, null), "QR config")
            val remote = parseStored(prefs.getString(PrefKeys.CONFIG_REMOTE_JSON, null), "Remote config")
            val result = if (qr == null && hasQrConfig(ctx)) {
                MergeResult(KioskConfig(qrProblem = "The QR config is not valid JSON. The defaults are active"), emptyList())
            } else {
                merge(qr, remote)
            }
            result.notes.forEach { Log.w(TAG, it) }
            cached = result.config
            return result.config
        }

        fun hasQrConfig(ctx: Context): Boolean = ctx.kioskPrefs().contains(PrefKeys.CONFIG_QR_JSON)

        /** Saves the config string from the provisioning admin extras, if there is one. */
        fun saveQr(ctx: Context, bundle: PersistableBundle?) {
            val json = bundle?.getString(EXTRAS_KEY)
            if (json == null) {
                Log.w(TAG, "No '$EXTRAS_KEY' string in the admin extras")
                return
            }
            saveQrJson(ctx, json)
        }

        /**
         * Stores [json] as the QR config. The remote config, the fetch state and
         * the local PIN belong to the QR config under which they were made, so
         * they are removed. The maintenance window opens again, so that the
         * phone fetches and installs what the new config names.
         */
        fun saveQrJson(ctx: Context, json: String) {
            ctx.kioskPrefs().edit()
                .putString(PrefKeys.CONFIG_QR_JSON, json)
                .remove(PrefKeys.CONFIG_REMOTE_JSON)
                .remove(PrefKeys.CONFIG_FETCH_BOOT_COUNT)
                .remove(PrefKeys.CONFIG_FETCH_WALL_MS)
                .remove(PrefKeys.CONFIG_FETCH_ERROR)
                .remove(PrefKeys.PIN_HASH_LOCAL)
                .remove(PrefKeys.NEON_LAUNCHED_BOOT_COUNT)
                .commit()
            cached = null
            Log.i(TAG, "QR config saved (${json.length} chars)")
        }

        /**
         * Stores a remote config that passed [checkRemote], and records that the
         * fetch for this boot is done.
         */
        fun saveRemote(ctx: Context, json: String) {
            ctx.kioskPrefs().edit()
                .putString(PrefKeys.CONFIG_REMOTE_JSON, json)
                .putInt(PrefKeys.CONFIG_FETCH_BOOT_COUNT, KioskState.bootCount(ctx))
                // Wall-clock time, for the Status screen only. No deadline uses it.
                .putLong(PrefKeys.CONFIG_FETCH_WALL_MS, System.currentTimeMillis())
                .remove(PrefKeys.CONFIG_FETCH_ERROR)
                .commit()
            cached = null
            Log.i(TAG, "Remote config saved (${json.length} chars)")
        }

        /** The PIN hash that admin mode checks. A PIN set on the phone has precedence over the QR code. */
        fun effectivePinHash(ctx: Context): String? =
            ctx.kioskPrefs().getString(PrefKeys.PIN_HASH_LOCAL, null) ?: load(ctx).pinHash

        fun saveLocalPinHash(ctx: Context, hash: String) {
            ctx.kioskPrefs().edit().putString(PrefKeys.PIN_HASH_LOCAL, hash).commit()
        }

        private fun parseStored(text: String?, what: String): JSONObject? {
            if (text == null) return null
            return try {
                JSONObject(text)
            } catch (e: JSONException) {
                Log.e(TAG, "$what is not valid JSON: ${e.message}")
                null
            }
        }

        // ---- Parsing (org.json and JDK only) ----

        private fun schemaOf(o: JSONObject): Int? {
            if (!o.has(KEY_SCHEMA)) return SCHEMA
            return asLong(o.opt(KEY_SCHEMA))?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        }

        private fun describeSchema(o: JSONObject): String = o.opt(KEY_SCHEMA)?.toString() ?: "null"

        /**
         * Reads the known keys from [o]. A missing or null key gets its default.
         * A bad value also gets its default, and adds a line to [problems].
         */
        private fun parse(o: JSONObject, problems: MutableList<String>): KioskConfig {
            val p = Parser(problems)
            return KioskConfig(
                pinHash = p.string(o, "pin_hash")?.let {
                    if (Pin.isValidHash(it)) it else p.bad("pin_hash", "not a PIN hash")
                },
                neonPackage = p.string(o, "neon_package") ?: DEFAULT_NEON_PACKAGE,
                neonCertSha256 = p.sha256(o, "neon_cert_sha256", "neon_cert_sha256"),
                configUrl = p.string(o, "config_url"),
                configToken = p.string(o, "config_token"),
                allowAdb = p.bool(o, "allow_adb", false),
                allowAccounts = p.bool(o, "allow_accounts", false),
                userWifi = p.bool(o, "user_wifi", false),
                neonApk = p.apkSpec(o, "neon_apk"),
                dpcApk = p.apkSpec(o, "dpc_apk"),
                wifi = p.wifi(o),
                updates = p.updates(o),
                supportedSdkMax = p.int(o, "supported_sdk_max", DEFAULT_SUPPORTED_SDK_MAX, 1..10_000),
                hidePackages = p.stringList(o, "hide_packages"),
                lockTaskExtraPackages = p.stringList(o, "lock_task_extra_packages"),
                bounceDelayS = p.int(o, "bounce_delay_s", DEFAULT_BOUNCE_DELAY_S, BOUNCE_DELAY_RANGE),
                relockAfterS = p.int(o, "relock_after_s", DEFAULT_RELOCK_AFTER_S, RELOCK_AFTER_RANGE),
                screenOffTimeoutS = p.int(
                    o, "screen_off_timeout_s", DEFAULT_SCREEN_OFF_TIMEOUT_S, SCREEN_OFF_TIMEOUT_RANGE,
                ),
            )
        }

        // The platform org.json and the org.json:json test artifact coerce types
        // differently in optInt, optString and similar calls. These readers look
        // at the raw value, so that the tests see what the phone does.
        private fun asLong(v: Any?): Long? {
            if (v !is Number) return null
            val d = v.toDouble()
            val l = v.toLong()
            return if (d == l.toDouble()) l else null
        }

        private fun present(o: JSONObject, key: String): Any? =
            o.opt(key)?.takeIf { it != JSONObject.NULL }

        private class Parser(val problems: MutableList<String>) {
            /** Records a problem and returns null, so that a call site can use it as the fallback value. */
            fun bad(path: String, why: String): Nothing? {
                problems += "$path: $why"
                return null
            }

            fun string(o: JSONObject, key: String, path: String = key): String? {
                val v = present(o, key) ?: return null
                if (v !is String) return bad(path, "must be a string")
                if (v.isEmpty()) return bad(path, "must not be empty")
                return v
            }

            fun bool(o: JSONObject, key: String, default: Boolean): Boolean {
                val v = present(o, key) ?: return default
                return v as? Boolean ?: (bad(key, "must be true or false") ?: default)
            }

            fun int(o: JSONObject, key: String, default: Int, range: IntRange): Int {
                val v = present(o, key) ?: return default
                val n = asLong(v) ?: return bad(key, "must be an integer") ?: default
                if (n < range.first || n > range.last) {
                    return bad(key, "must be from ${range.first} to ${range.last}") ?: default
                }
                return n.toInt()
            }

            fun sha256(o: JSONObject, key: String, path: String): String? {
                val raw = string(o, key, path) ?: return null
                // apksigner and keytool print digests with colons and in upper case.
                val hex = raw.replace(":", "").lowercase()
                return if (HEX_64.matches(hex)) hex else bad(path, "must be 64 hex digits")
            }

            fun stringList(o: JSONObject, key: String): List<String> {
                val v = present(o, key) ?: return emptyList()
                if (v !is JSONArray) return bad(key, "must be an array") ?: emptyList()
                val out = ArrayList<String>(v.length())
                for (i in 0 until v.length()) {
                    val item = v.opt(i)
                    if (item is String && item.isNotEmpty()) out += item else bad("$key[$i]", "must be a non-empty string")
                }
                return out
            }

            /** A spec with any bad part is dropped as a whole. Half of a pin is not a pin. */
            fun apkSpec(o: JSONObject, key: String): ApkSpec? {
                val v = present(o, key) ?: return null
                if (v !is JSONObject) return bad(key, "must be an object")
                val versionCode = asLong(present(v, "version_code"))
                if (versionCode == null || versionCode < 1) return bad("$key.version_code", "must be a positive integer")
                val array = present(v, "files") as? JSONArray
                if (array == null || array.length() == 0) return bad("$key.files", "must be a non-empty array")
                val files = ArrayList<ApkFile>(array.length())
                for (i in 0 until array.length()) {
                    val path = "$key.files[$i]"
                    val entry = array.opt(i) as? JSONObject ?: return bad(path, "must be an object")
                    val url = string(entry, "url", "$path.url") ?: return bad("$path.url", "is necessary")
                    val sha = sha256(entry, "sha256", "$path.sha256") ?: return bad("$path.sha256", "is necessary")
                    files += ApkFile(url, sha)
                }
                return ApkSpec(versionCode, files)
            }

            fun wifi(o: JSONObject): List<WifiNetwork> {
                val v = present(o, "wifi") ?: return emptyList()
                if (v !is JSONArray) return bad("wifi", "must be an array") ?: emptyList()
                val out = ArrayList<WifiNetwork>(v.length())
                for (i in 0 until v.length()) {
                    val path = "wifi[$i]"
                    val entry = v.opt(i) as? JSONObject
                    if (entry == null) {
                        bad(path, "must be an object")
                        continue
                    }
                    val network = wifiEntry(entry, path) ?: continue
                    if (out.any { it.ssid == network.ssid }) {
                        bad(path, "duplicate ssid")
                    } else {
                        out.add(network)
                    }
                }
                return out
            }

            private fun wifiEntry(e: JSONObject, path: String): WifiNetwork? {
                val ssid = string(e, "ssid", "$path.ssid") ?: return bad("$path.ssid", "is necessary")
                val password = string(e, "password", "$path.password")
                return when (string(e, "security", "$path.security")?.lowercase()) {
                    "open" -> WifiNetwork(ssid, "open")
                    "psk" -> {
                        if (password == null) return bad("$path.password", "is necessary for psk")
                        WifiNetwork(ssid, "psk", password = password)
                    }
                    "eap" -> {
                        val eap = string(e, "eap", "$path.eap")?.lowercase()
                        if (eap != "peap" && eap != "ttls") return bad("$path.eap", "must be peap or ttls")
                        val phase2 = string(e, "phase2", "$path.phase2")?.lowercase()
                        if (phase2 != "mschapv2" && phase2 != "pap") return bad("$path.phase2", "must be mschapv2 or pap")
                        val identity = string(e, "identity", "$path.identity")
                            ?: return bad("$path.identity", "is necessary for eap")
                        if (password == null) return bad("$path.password", "is necessary for eap")
                        WifiNetwork(
                            ssid, "eap", password, eap, phase2, identity,
                            anonymousIdentity = string(e, "anonymous_identity", "$path.anonymous_identity"),
                            domain = string(e, "domain", "$path.domain"),
                            caPem = string(e, "ca_pem", "$path.ca_pem"),
                        )
                    }
                    else -> bad("$path.security", "must be open, psk or eap")
                }
            }

            fun updates(o: JSONObject): UpdatePolicy {
                val v = present(o, "updates") ?: return UpdatePolicy()
                if (v !is JSONObject) return bad("updates", "must be an object") ?: UpdatePolicy()
                val mode = when (val m = string(v, "mode", "updates.mode") ?: UpdatePolicy.MODE_POSTPONE) {
                    UpdatePolicy.MODE_POSTPONE, UpdatePolicy.MODE_NONE -> m
                    else -> bad("updates.mode", "must be postpone or none") ?: UpdatePolicy.MODE_POSTPONE
                }
                val freeze = ArrayList<FreezeWindow>()
                val array = present(v, "freeze")
                if (array != null && array !is JSONArray) bad("updates.freeze", "must be an array")
                if (array is JSONArray) {
                    for (i in 0 until array.length()) {
                        val path = "updates.freeze[$i]"
                        val entry = array.opt(i) as? JSONObject
                        val start = entry?.let { monthDay(it, "start", "$path.start") }
                        val end = entry?.let { monthDay(it, "end", "$path.end") }
                        if (start != null && end != null) freeze += FreezeWindow(start, end) else bad(path, "needs start and end as MM-DD")
                    }
                }
                return UpdatePolicy(mode, freeze)
            }

            private fun monthDay(o: JSONObject, key: String, path: String): String? {
                val s = string(o, key, path) ?: return null
                if (!MM_DD.matches(s)) return null
                return try {
                    MonthDay.of(s.substring(0, 2).toInt(), s.substring(3, 5).toInt())
                    s
                } catch (e: DateTimeException) {
                    null
                }
            }
        }

        private fun appendJsonString(out: StringBuilder, s: String) {
            out.append('"')
            for (c in s) {
                when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)
                    c < ' ' -> out.append("\\u%04x".format(c.code))
                    else -> out.append(c)
                }
            }
            out.append('"')
        }
    }
}
