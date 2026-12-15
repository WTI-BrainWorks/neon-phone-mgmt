// File scope, not class scope: the Kotlin compiler that AGP bundles also reports
// the import of a deprecated class. The class comment gives the reason for the
// deprecated API.
@file:Suppress("DEPRECATION")

package org.neonkiosk

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiEnterpriseConfig
import android.net.wifi.WifiManager
import android.util.Log
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Keeps the Wi-Fi networks of the phone equal to the `wifi` list of the config.
 *
 * WifiConfiguration and enableNetwork are deprecated for ordinary apps, but the
 * platform keeps them for device owners, and they are the only API that adds a
 * saved network with no user action.
 *
 * A device owner needs only ACCESS_WIFI_STATE and CHANGE_WIFI_STATE for these
 * calls. getCallerConfiguredNetworks() returns only the networks that this app
 * created, so a network that the operator added by hand in admin mode is never
 * changed or removed here.
 *
 * A network that a person added in WifiActivity is also a network that this app
 * created. The record in the prefs ([userNetworks]) is the only thing that
 * tells it from a config network that left the config.
 */
object WifiProvisioner {
    private const val TAG = "WifiProvisioner"
    private val RAW_PSK = Regex("[0-9A-Fa-f]{64}")

    /**
     * Policy.applyAll calls this on each Home press, and an update of the
     * connected network can cause a reconnect in the middle of a recording or a
     * stream. Thus:
     * - a full apply (update all, remove the rest) runs only when the config
     *   changed or when [force] is set ("Refresh config" in admin mode);
     * - when the config is the same but a network is missing on the phone, only
     *   the missing network is added. The other networks are not touched.
     *
     * With an unchanged config and all networks present, the only Wi-Fi call is
     * getCallerConfiguredNetworks().
     */
    fun applyIfChanged(ctx: Context, wifi: List<WifiNetwork>, force: Boolean = false): String {
        val prefs = ctx.kioskPrefs()
        val wantedHash = KioskConfig.wifiSha256(wifi)
        val changed = prefs.getString(PrefKeys.WIFI_APPLIED_SHA256, null) != wantedHash
        // A phone that never had a Wi-Fi config needs no Wi-Fi call at all.
        if (!force && changed && wifi.isEmpty() && !prefs.contains(PrefKeys.WIFI_APPLIED_SHA256)) {
            return "unchanged (no networks in the config)"
        }

        val manager = ctx.getSystemService(WifiManager::class.java)
        val existing = manager.callerConfiguredNetworks.orEmpty()
        val existingBySsid = existing.associateBy { it.SSID }

        if (!force && !changed) {
            val missing = wifi.filter { quote(it.ssid) !in existingBySsid }
            if (missing.isEmpty()) return "unchanged"
            val added = missing.count { upsert(manager, it, null) }
            return "added $added of ${missing.size} missing networks"
        }

        var ok = 0
        for (network in wifi) {
            if (upsert(manager, network, existingBySsid[quote(network.ssid)])) ok++
        }
        val wantedSsids = wifi.mapTo(HashSet()) { quote(it.ssid) }
        // The config wins when it names an SSID that a person added before. The
        // loop above gave that saved network the credentials of the config. It
        // is a config network from now on, and without the record it is
        // removed when it leaves the config, as each config network is.
        val user = userNetworks(ctx)
        val userSsids = user.keys.mapTo(HashSet()) { quote(it) }
        if (userSsids.removeAll(wantedSsids)) saveUserNetworks(ctx, user.filterKeys { quote(it) in userSsids })
        var removed = 0
        // The platform lists one saved network one time for each security type
        // that it can use (for example WPA2 and WPA3), with the same network id.
        for (old in existing.distinctBy { it.networkId }) {
            if (old.SSID in wantedSsids || old.SSID in userSsids) continue
            if (manager.removeNetwork(old.networkId)) removed++ else Log.w(TAG, "Cannot remove ${old.SSID}")
        }
        // Stored also when a network failed. If not, each Home press would do
        // the full apply again. A failed network is still missing on the phone,
        // so the add-only path above tries it again.
        prefs.edit().putString(PrefKeys.WIFI_APPLIED_SHA256, wantedHash).apply()
        return "applied $ok of ${wifi.size} networks, removed $removed"
    }

    /** The networks that a person added in WifiActivity: SSID to security ("open", "psk" or "sae"). */
    fun userNetworks(ctx: Context): Map<String, String> =
        ctx.kioskPrefs().getStringSet(PrefKeys.WIFI_USER_NETWORKS, emptySet()).orEmpty()
            .associate { decodeUserNetwork(it) }

    fun rememberUserNetwork(ctx: Context, ssid: String, security: String) {
        saveUserNetworks(ctx, userNetworks(ctx) + (ssid to security))
    }

    fun forgetUserNetwork(ctx: Context, ssid: String) {
        saveUserNetworks(ctx, userNetworks(ctx) - ssid)
    }

    private fun saveUserNetworks(ctx: Context, networks: Map<String, String>) {
        ctx.kioskPrefs().edit()
            .putStringSet(PrefKeys.WIFI_USER_NETWORKS, networks.mapTo(HashSet()) { encodeUserNetwork(it.key, it.value) })
            .commit()
    }

    // The security comes first: it has no colon, and an SSID can have one.
    internal fun encodeUserNetwork(ssid: String, security: String) = "$security:$ssid"

    internal fun decodeUserNetwork(entry: String) = entry.substringAfter(':') to entry.substringBefore(':')

    private fun upsert(manager: WifiManager, network: WifiNetwork, existing: WifiConfiguration?): Boolean {
        val id = save(manager, network, existing) ?: return false
        // false: make the network available for auto-connect, but do not
        // disconnect from the current network.
        if (!manager.enableNetwork(id, false)) Log.w(TAG, "enableNetwork failed for ${network.ssid}")
        return true
    }

    /**
     * Saves [network] on the phone, as an update of [existing] if there is one.
     * Returns the network id, or null.
     *
     * WifiActivity adds its networks through this function, so that only one
     * place builds a WifiConfiguration.
     */
    fun save(manager: WifiManager, network: WifiNetwork, existing: WifiConfiguration? = null): Int? {
        val config = try {
            build(network)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot build the config for ${network.ssid}", e)
            return null
        }
        if (existing != null) config.networkId = existing.networkId
        var result = manager.addNetworkPrivileged(config)
        if (result.statusCode != WifiManager.AddNetworkResult.STATUS_SUCCESS && existing != null) {
            // The platform can refuse an update that changes the security type.
            Log.w(TAG, "Update of ${network.ssid} failed with status ${result.statusCode}. Adding it again")
            manager.removeNetwork(existing.networkId)
            config.networkId = -1
            result = manager.addNetworkPrivileged(config)
        }
        Log.i(TAG, "addNetworkPrivileged ${network.ssid}: status=${result.statusCode} id=${result.networkId}")
        return result.networkId.takeIf { result.statusCode == WifiManager.AddNetworkResult.STATUS_SUCCESS }
    }

    private fun build(network: WifiNetwork): WifiConfiguration {
        val config = WifiConfiguration()
        config.SSID = quote(network.ssid)
        when (network.security) {
            "open" -> config.setSecurityParams(WifiConfiguration.SECURITY_TYPE_OPEN)
            "psk" -> {
                config.setSecurityParams(WifiConfiguration.SECURITY_TYPE_PSK)
                val password = network.password.orEmpty()
                // 64 hex digits are a raw key, which the platform takes without quotes.
                config.preSharedKey = if (RAW_PSK.matches(password)) password else quote(password)
            }
            // Not a value of the config. WifiActivity uses it for a network that
            // offers WPA3-Personal only. A "psk" network also joins an access
            // point that offers the two types.
            "sae" -> {
                config.setSecurityParams(WifiConfiguration.SECURITY_TYPE_SAE)
                config.preSharedKey = quote(network.password.orEmpty())
            }
            "eap" -> {
                config.setSecurityParams(WifiConfiguration.SECURITY_TYPE_EAP)
                config.enterpriseConfig = enterprise(network)
            }
            else -> throw IllegalArgumentException("Unknown security '${network.security}'")
        }
        return config
    }

    private fun enterprise(network: WifiNetwork): WifiEnterpriseConfig {
        val enterprise = WifiEnterpriseConfig()
        enterprise.eapMethod = when (network.eap) {
            "peap" -> WifiEnterpriseConfig.Eap.PEAP
            "ttls" -> WifiEnterpriseConfig.Eap.TTLS
            else -> throw IllegalArgumentException("Unknown eap '${network.eap}'")
        }
        enterprise.phase2Method = when (network.phase2) {
            "mschapv2" -> WifiEnterpriseConfig.Phase2.MSCHAPV2
            "pap" -> WifiEnterpriseConfig.Phase2.PAP
            else -> throw IllegalArgumentException("Unknown phase2 '${network.phase2}'")
        }
        enterprise.identity = network.identity
        network.anonymousIdentity?.let { enterprise.anonymousIdentity = it }
        enterprise.password = network.password
        // The platform rejects a PEAP or TTLS network that has no server check.
        // Without ca_pem and domain, addNetworkPrivileged reports the reason.
        network.domain?.let { enterprise.domainSuffixMatch = it }
        network.caPem?.let { pem ->
            val certificates = CertificateFactory.getInstance("X.509")
                .generateCertificates(pem.byteInputStream(Charsets.US_ASCII))
                .map { it as X509Certificate }
            when (certificates.size) {
                0 -> throw IllegalArgumentException("ca_pem has no certificate")
                1 -> enterprise.caCertificate = certificates[0]
                else -> enterprise.caCertificates = certificates.toTypedArray()
            }
        }
        return enterprise
    }

    /** WifiConfiguration takes the SSID and a passphrase in double quotes. */
    fun quote(s: String) = "\"$s\""

    /**
     * The opposite of [quote]. Null for an SSID that is not text: the platform
     * gives such an SSID as hex digits with no quotes, and "<unknown ssid>"
     * when the app has no right to read the name.
     */
    fun unquote(s: String?): String? =
        if (s != null && s.length > 2 && s.startsWith('"') && s.endsWith('"')) s.substring(1, s.length - 1) else null
}
