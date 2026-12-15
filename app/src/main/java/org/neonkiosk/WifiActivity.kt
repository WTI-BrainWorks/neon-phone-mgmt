// File scope, for the reason that WifiProvisioner gives. Its class comment also
// says why the deprecated Wi-Fi calls are the correct ones for a device owner.
@file:Suppress("DEPRECATION")

package org.neonkiosk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The Wi-Fi screen for a person who does not have the admin PIN (`user_wifi`).
 *
 * The system Wi-Fi panel is part of the Settings app, and lock task mode
 * permits whole packages only. Thus the kiosk app has its own screen, which
 * adds networks with the rights of the device owner. Lock task mode stays on.
 *
 * This activity must stay in the HomeActivity task (no taskAffinity, no
 * NEW_TASK), so that the kiosk task stays the one root locked task.
 *
 * It starts no activity of a different package. A network with a sign-in page
 * thus cannot be used: only the system can start the system sign-in app.
 *
 * All Wi-Fi work stops in onStop. A connect attempt that has no result at that
 * time counts as failed.
 */
class WifiActivity : Activity() {
    /**
     * One row of the list. [security] is "open", "psk" or "sae" for a network
     * that this screen can add, and null for each other type.
     */
    private class Entry(val ssid: String, val security: String?, val inRange: Boolean)

    /**
     * A connect request that has no result yet. [addedAs] is the security of
     * the network if this request added it, and null for a network that was
     * already saved. [before] is the Wi-Fi connection at the time of the request.
     */
    private class Attempt(val ssid: String, val networkId: Int, val addedAs: String?, val before: Network?)

    private val handler = Handler(Looper.getMainLooper())
    private val idleFinish = Runnable { finish() }
    private val connectTimeout = Runnable { failAttempt() }

    private lateinit var wifi: WifiManager
    private lateinit var connectivity: ConnectivityManager
    private lateinit var statusView: TextView
    private lateinit var portalView: TextView
    private lateinit var messageView: TextView
    private lateinit var body: LinearLayout

    private var config = KioskConfig()

    // False when the app has no location permission or location is off. The
    // platform then gives no scan results and no network names.
    private var canScan = false
    private var wifiOn = false
    private var scanNote = ""
    private var askingPassword = false
    private var attempt: Attempt? = null

    // SSID to network id, for all saved networks that the platform shows to this app.
    private var savedIds: Map<String, Int> = emptyMap()
    private var ownSsids: Set<String> = emptySet()

    private var wifiNetwork: Network? = null
    private var wifiCapabilities: NetworkCapabilities? = null

    private val scanReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == WifiManager.WIFI_STATE_CHANGED_ACTION) {
                // The broadcast is sticky, and it also reports the states
                // between off and on. Only a change of on/off needs work.
                val on = wifi.isWifiEnabled
                if (on == wifiOn) return
                wifiOn = on
                showStatus()
                scan()
                return
            }
            if (!canScan) return
            // False: the scan failed, and the platform still has the results of an earlier scan.
            val fresh = intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)
            scanNote = if (fresh) "" else SCAN_NOT_NEW
            showList()
        }
    }

    // The flag makes the platform include the network name, which it gives
    // only to an app with the location permission.
    private val networkCallback = object : ConnectivityManager.NetworkCallback(
        ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO,
    ) {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            wifiNetwork = network
            wifiCapabilities = capabilities
            showStatus()
            checkAttempt()
        }

        override fun onLost(network: Network) {
            if (network != wifiNetwork) return
            wifiNetwork = null
            wifiCapabilities = null
            showStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = KioskConfig.load(this)
        if (!config.userWifi || !getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)) {
            finish()
            return
        }
        wifi = applicationContext.getSystemService(WifiManager::class.java)
        connectivity = getSystemService(ConnectivityManager::class.java)
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        canScan = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            getSystemService(LocationManager::class.java).isLocationEnabled
        wifiOn = wifi.isWifiEnabled
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
        registerReceiver(scanReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            networkCallback,
            handler,
        )
        showStatus()
        scan()
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(scanReceiver)
        connectivity.unregisterNetworkCallback(networkCallback)
        // Nothing watches the result from here on.
        failAttempt()
        wifiNetwork = null
        wifiCapabilities = null
    }

    override fun onResume() {
        super.onResume()
        restartIdleTimer()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(idleFinish)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        restartIdleTimer()
    }

    private fun restartIdleTimer() {
        handler.removeCallbacks(idleFinish)
        handler.postDelayed(idleFinish, IDLE_FINISH_MS)
    }

    // ---- Connection state ----

    /** The name of the connected network, or null when there is none or the platform hides it. */
    private fun connectedSsid(): String? =
        WifiProvisioner.unquote((wifiCapabilities?.transportInfo as? WifiInfo)?.ssid)

    private fun showStatus() {
        val capabilities = wifiCapabilities
        var portal = ""
        val status = if (capabilities == null) {
            if (wifi.isWifiEnabled) "Not connected" else "Wi-Fi is off"
        } else {
            val name = connectedSsid()?.let { "Connected to $it" } ?: "Connected"
            when {
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> {
                    portal = "This network needs a sign-in page. The kiosk cannot show it. " +
                        "Use a different network or a phone hotspot."
                    "$name, no internet"
                }
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "$name, with internet"
                else -> "$name, no internet"
            }
        }
        // The platform reports each change of the connection, also of the
        // signal. An equal text must not start a new layout pass.
        if (statusView.text.toString() != status) statusView.text = status
        if (portalView.text.toString() != portal) portalView.text = portal
    }

    private fun say(message: String) {
        messageView.text = message
    }

    // ---- List ----

    private fun scan() {
        scanNote = when {
            !wifiOn -> ""
            !canScan -> "The network list is not available"
            wifi.startScan() -> "Scanning..."
            // The platform permits only some scans in each 2 minutes.
            else -> SCAN_NOT_NEW
        }
        showList()
    }

    private fun showList() {
        // A scan result must not replace the password form while a person types.
        if (askingPassword) return
        readSaved()
        val user = WifiProvisioner.userNetworks(this)
        body.removeAllViews()
        body.addView(button("Back") { finish() })
        if (!wifiOn) {
            // A person in the kiosk has no other control for Wi-Fi: the status
            // bar is off. A device owner has an exemption from the rule that
            // stops apps from turning Wi-Fi on.
            body.addView(button("Turn Wi-Fi on") { if (!wifi.setWifiEnabled(true)) say("Could not turn Wi-Fi on.") })
            return
        }
        body.addView(
            button("Scan again") {
                // The result of an earlier connect request says nothing about the new list.
                say("")
                scan()
            },
        )
        if (scanNote.isNotEmpty()) body.addView(KioskUi.text(this, 15f, KioskUi.DIM).apply { text = scanNote })
        val entries = entries(user)
        if (entries.isEmpty()) body.addView(KioskUi.text(this, 15f, KioskUi.DIM).apply { text = "No networks" })
        for (entry in entries) {
            body.addView(button("${entry.ssid}\n${label(entry)}") { onTap(entry) })
            // Only for a network from this screen. The config and the operator
            // own the other saved networks.
            if (entry.ssid in user && entry.ssid in ownSsids) {
                body.addView(button("Forget ${entry.ssid}") { forget(entry.ssid) })
            }
        }
    }

    /**
     * Reads the saved networks. The list of all networks needs the location
     * permission. It is necessary because a device owner can change each
     * saved network: a tap on a network that the operator added by hand must
     * connect to it, and must not write a new password over it.
     */
    // canScan is the permission check. Lint does not follow it through the field.
    @SuppressLint("MissingPermission")
    private fun readSaved() {
        val own = wifi.callerConfiguredNetworks.orEmpty()
        val all = if (canScan) wifi.configuredNetworks.orEmpty() else emptyList()
        ownSsids = own.mapNotNullTo(HashSet()) { WifiProvisioner.unquote(it.SSID) }
        savedIds = (all + own).mapNotNull { saved -> WifiProvisioner.unquote(saved.SSID)?.let { it to saved.networkId } }
            .toMap()
    }

    /** The networks in range, strongest first, then the saved networks of the config and of this screen. */
    @SuppressLint("MissingPermission")
    private fun entries(user: Map<String, String>): List<Entry> {
        val types = LinkedHashMap<String, HashSet<Int>>()
        if (canScan) {
            for (result in wifi.scanResults.orEmpty().sortedByDescending { it.level }) {
                val ssid = WifiProvisioner.unquote(result.wifiSsid?.toString()) ?: continue
                // A hidden network can send a name of zero bytes.
                if (ssid.isBlank() || '\u0000' in ssid) continue
                // One row for each name. An access point has one entry for each radio.
                types.getOrPut(ssid) { HashSet() }.addAll(result.securityTypes.asIterable())
            }
        }
        val entries = types.mapTo(ArrayList()) { Entry(it.key, userWifiSecurity(it.value), inRange = true) }
        for (network in config.wifi) {
            if (network.ssid !in types) entries += Entry(network.ssid, network.security, inRange = false)
        }
        val managed = config.wifi.mapTo(HashSet()) { it.ssid }
        for ((ssid, security) in user) {
            if (ssid !in types && ssid !in managed && ssid in ownSsids) entries += Entry(ssid, security, inRange = false)
        }
        return entries
    }

    private fun isManaged(ssid: String) = config.wifi.any { it.ssid == ssid }

    private fun label(entry: Entry): String {
        val managed = isManaged(entry.ssid)
        val saved = entry.ssid in savedIds
        val parts = ArrayList<String>(3)
        when {
            entry.security == "open" -> parts += "open"
            entry.security != null -> parts += "secured"
            // An enterprise network that is saved: the tap works.
            !managed && !saved -> parts += "not supported"
        }
        if (managed) parts += "managed" else if (saved) parts += "saved"
        if (canScan && !entry.inRange) parts += "not in range"
        return parts.joinToString(", ")
    }

    private fun onTap(entry: Entry) {
        val id = savedIds[entry.ssid]
        when {
            // Also a guard: the connected network is a saved network, also
            // when the platform did not list it. It must not be added again.
            entry.ssid == connectedSsid() -> say("Connected to ${entry.ssid}")
            id != null -> connect(entry.ssid, id, addedAs = null)
            // The config owns this name. This screen must not add its own version.
            isManaged(entry.ssid) -> say("Could not connect. This network is not on the phone.")
            entry.security == null -> say("This network type needs the lab configuration.")
            entry.security == "open" -> add(WifiNetwork(entry.ssid, "open"))
            else -> showPassword(entry.ssid, entry.security)
        }
    }

    private fun forget(ssid: String) {
        val id = savedIds[ssid]
        if (id != null && !wifi.removeNetwork(id)) Log.w(TAG, "Cannot remove $ssid")
        WifiProvisioner.forgetUserNetwork(this, ssid)
        say("Removed $ssid")
        showList()
    }

    // ---- Password ----

    private fun showPassword(ssid: String, security: String) {
        askingPassword = true
        say("")
        body.removeAllViews()
        // WPA3 has no minimum length. WPA2 has.
        val range = if (security == "sae") 1..63 else 8..63
        body.addView(KioskUi.text(this, 18f, Color.WHITE).apply { text = "Password for $ssid" })
        val field = EditText(this)
        // Visible text: a person cannot correct a hidden Wi-Fi password on a phone keyboard.
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        field.imeOptions = EditorInfo.IME_ACTION_DONE
        field.hint = "${range.first} to ${range.last} characters"
        field.setTextColor(Color.WHITE)
        field.setHintTextColor(KioskUi.DIM)
        // Typing goes to the keyboard window, so onUserInteraction does not see it.
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = restartIdleTimer()
        })
        val close = {
            field.windowInsetsController?.hide(WindowInsets.Type.ime())
            askingPassword = false
            showList()
        }
        val submit = {
            val password = field.text.toString()
            if (password.length in range) {
                close()
                add(WifiNetwork(ssid, security, password))
            } else {
                say("The password must have ${range.first} to ${range.last} characters.")
            }
        }
        field.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) submit()
            true
        }
        body.addView(field)
        body.addView(button("Connect") { submit() })
        body.addView(button("Back") { close() })
        field.requestFocus()
        field.post { field.windowInsetsController?.show(WindowInsets.Type.ime()) }
    }

    // ---- Connect ----

    private fun add(network: WifiNetwork) {
        val id = WifiProvisioner.save(wifi, network)
        if (id == null) {
            say(failureText(network.security))
            return
        }
        connect(network.ssid, id, addedAs = network.security)
    }

    private fun connect(ssid: String, networkId: Int, addedAs: String?) {
        abandonAttempt()
        attempt = Attempt(ssid, networkId, addedAs, wifiNetwork)
        // true: join this network now. A device owner has an exemption from
        // the rule that makes this call fail for new apps.
        if (!wifi.enableNetwork(networkId, true)) {
            failAttempt()
            return
        }
        say("Connecting...")
        handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
    }

    private fun checkAttempt() {
        val current = attempt ?: return
        val name = connectedSsid()
        val connected = if (name != null) {
            // Only a connection that started after the request proves the
            // password of a network that the request added.
            name == current.ssid && (current.addedAs == null || wifiNetwork != current.before)
        } else {
            // The platform hides the name (no location permission). A new
            // Wi-Fi connection after the request is then the only sign. It is
            // not proof, because the phone can go back to a different saved
            // network. Thus it never keeps a network that this request added.
            current.addedAs == null && wifiNetwork != null && wifiNetwork != current.before
        }
        if (!connected) return
        attempt = null
        handler.removeCallbacks(connectTimeout)
        if (current.addedAs != null) {
            WifiProvisioner.rememberUserNetwork(this, current.ssid, current.addedAs)
            showList()
        }
        say(if (name != null) "Connected to ${current.ssid}" else "Connected")
    }

    private fun failAttempt() {
        val failed = attempt ?: return
        abandonAttempt()
        say(failureText(failed.addedAs))
    }

    /**
     * Ends an attempt that did not connect. A network that the attempt added
     * goes away again: a network with a wrong password must not stay on the
     * phone. A network that was saved before stays as it was.
     */
    private fun abandonAttempt() {
        val abandoned = attempt ?: return
        attempt = null
        handler.removeCallbacks(connectTimeout)
        if (abandoned.addedAs != null && !wifi.removeNetwork(abandoned.networkId)) {
            Log.w(TAG, "Cannot remove ${abandoned.ssid}")
        }
    }

    /** [security] is the security of a network that the person gave a password for, if there was one. */
    private fun failureText(security: String?) =
        if (security == "psk" || security == "sae") "Could not connect. Check the password." else "Could not connect."

    // ---- Views ----

    private fun buildUi() {
        val pad = KioskUi.dp(this, 24)
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(KioskUi.BACKGROUND)
        scroll.isFillViewport = true
        // targetSdk 35 draws behind the system bars, and the keyboard no longer
        // resizes the window. The padding keeps the password field above both.
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
            )
            view.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad)
            insets
        }
        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.addView(KioskUi.text(this, 22f, Color.WHITE).apply { text = "Wi-Fi" })
        statusView = KioskUi.text(this, 18f, Color.WHITE)
        portalView = KioskUi.text(this, 15f, KioskUi.WARNING)
        messageView = KioskUi.text(this, 16f, Color.WHITE)
        body = LinearLayout(this)
        body.orientation = LinearLayout.VERTICAL
        content.addView(statusView)
        content.addView(portalView)
        content.addView(messageView)
        content.addView(body)
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        KioskUi.button(this, label, onClick).apply { minHeight = KioskUi.dp(this@WifiActivity, 64) }

    private companion object {
        const val TAG = "WifiActivity"
        const val IDLE_FINISH_MS = 120_000L

        // A join takes a few seconds. No connection after this time counts as
        // a failure, for example a wrong password.
        const val CONNECT_TIMEOUT_MS = 25_000L
        const val SCAN_NOT_NEW = "A new scan is not possible now. This is the last list."
    }
}

/**
 * The security with which WifiActivity adds a network that has these scan
 * security types (WifiInfo.SECURITY_TYPE_*), or null when it cannot add the
 * network (enterprise, WEP and others).
 *
 * PSK has precedence: an access point in WPA2/WPA3 transition mode offers the
 * two types, and the PSK type joins it on each phone.
 */
internal fun userWifiSecurity(types: Set<Int>): String? = when {
    WifiInfo.SECURITY_TYPE_PSK in types -> "psk"
    WifiInfo.SECURITY_TYPE_SAE in types -> "sae"
    WifiInfo.SECURITY_TYPE_OPEN in types -> "open"
    else -> null
}
