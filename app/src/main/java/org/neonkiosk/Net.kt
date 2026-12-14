package org.neonkiosk

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.MalformedURLException
import java.net.URL
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean

/** HTTP access for the remote config and the APK downloads. All calls block. */
object Net {
    private const val MAX_REDIRECTS = 5
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000

    /**
     * Opens [url] and returns a connection with status 200.
     *
     * Redirects are followed by hand, because HttpURLConnection gives no hook
     * to check the target: each hop must be HTTPS, and the bearer token must
     * not go to a host other than the one in the config. GitHub release
     * downloads, for example, redirect to a different host.
     *
     * Debug builds also permit cleartext HTTP, for tests with a local server.
     */
    fun open(ctx: Context, url: String, bearerToken: String? = null): HttpURLConnection {
        var current = URL(url)
        var token = bearerToken
        repeat(MAX_REDIRECTS + 1) {
            requireAllowedScheme(ctx, current)
            val connection = current.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            val status = try {
                connection.responseCode
            } catch (e: Exception) {
                // A timeout or a TLS failure. Without this, the socket would stay open.
                connection.disconnect()
                throw e
            }
            when (status) {
                HttpURLConnection.HTTP_OK -> return connection
                HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP,
                HttpURLConnection.HTTP_SEE_OTHER, 307, 308 -> {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    if (location == null) throw IOException("HTTP $status without a Location header")
                    val next = URL(current, location)
                    if (!sameOrigin(next, current)) token = null
                    current = next
                }
                else -> {
                    connection.disconnect()
                    throw IOException("HTTP $status from ${current.host}")
                }
            }
        }
        throw IOException("Too many redirects")
    }

    /**
     * The token for a download from [url]: [configToken] if [url] has the
     * origin of [configUrl], and null for each other origin.
     *
     * A lab server can protect its whole directory with the token, and then
     * the pinned APK needs it too. A different server, for example GitHub
     * release assets, must never see it.
     */
    fun tokenFor(url: String, configUrl: String?, configToken: String?): String? {
        if (configUrl == null || configToken == null) return null
        val same = try {
            sameOrigin(URL(url), URL(configUrl))
        } catch (e: MalformedURLException) {
            false
        }
        return if (same) configToken else null
    }

    /** True if scheme, host and effective port are equal. */
    fun sameOrigin(a: URL, b: URL): Boolean =
        a.protocol.equals(b.protocol, ignoreCase = true) && a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)

    /** Reads [url] as UTF-8 text. Fails when the body is larger than [maxBytes]. */
    fun fetchText(ctx: Context, url: String, bearerToken: String?, maxBytes: Int): String {
        val connection = open(ctx, url, bearerToken)
        try {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            connection.inputStream.use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > maxBytes) throw IOException("The response is larger than $maxBytes bytes")
                    out.write(buffer, 0, n)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            connection.disconnect()
        }
    }

    /** IPv4 addresses of the active network first, then its other addresses. */
    fun ipAddresses(ctx: Context): List<String> {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val addresses = cm.getLinkProperties(cm.activeNetwork ?: return emptyList())?.linkAddresses.orEmpty()
            .map { it.address }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        return addresses.sortedBy { if (it is Inet4Address) 0 else 1 }.mapNotNull { it.hostAddress }
    }

    /** Blocks until the phone has an active network, for [timeoutMs] at most. */
    fun waitForNetwork(ctx: Context, timeoutMs: Long) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (cm.activeNetwork == null && SystemClock.elapsedRealtime() < end) {
            Thread.sleep(500)
        }
    }

    private fun requireAllowedScheme(ctx: Context, url: URL) {
        if (url.protocol == "https") return
        val debuggable = ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (url.protocol == "http" && debuggable) return
        throw IOException("Refused ${url.protocol}://${url.host}: only HTTPS is permitted")
    }

    private fun effectivePort(url: URL): Int = if (url.port != -1) url.port else url.defaultPort
}

/**
 * Fetches the remote config from `config_url` on a background thread.
 *
 * A fetch that fails, or that returns a config that does not pass
 * [KioskConfig.checkRemote], changes nothing. The phone keeps the last good
 * remote config.
 *
 * [Maintenance] decides when a fetch is permitted.
 */
object ConfigFetcher {
    private const val TAG = "ConfigFetcher"
    private const val MAX_CONFIG_BYTES = 1024 * 1024

    // Right after boot, HomeActivity starts before Wi-Fi is connected. Without
    // this wait, the fetch after boot would always fail.
    private const val BOOT_NETWORK_WAIT_MS = 20_000L

    private val inFlight = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    // Main thread only. The network wait is for the cold start after boot. A
    // second attempt in the same process must not hold the kiosk for it again.
    private var firstAttemptStarted = false

    val isRunning: Boolean get() = inFlight.get()

    /** True when this boot has no successful fetch yet. */
    fun isDue(ctx: Context, config: KioskConfig): Boolean =
        config.configUrl != null &&
            ctx.kioskPrefs().getInt(PrefKeys.CONFIG_FETCH_BOOT_COUNT, -1) != KioskState.bootCount(ctx)

    /**
     * Starts a fetch. Returns false if there is no `config_url` or if a fetch
     * is already active. Call it on the main thread. [onDone] runs on the main
     * thread.
     *
     * [waitForNetwork] permits the wait for a network, for the first attempt of
     * this process only.
     */
    fun start(
        ctx: Context,
        config: KioskConfig,
        waitForNetwork: Boolean,
        onDone: (ok: Boolean, message: String) -> Unit,
    ): Boolean {
        val url = config.configUrl ?: return false
        if (!inFlight.compareAndSet(false, true)) return false
        val networkWaitMs = if (waitForNetwork && !firstAttemptStarted) BOOT_NETWORK_WAIT_MS else 0
        firstAttemptStarted = true
        val app = ctx.applicationContext
        Thread({
            var error: String? = null
            try {
                if (networkWaitMs > 0) Net.waitForNetwork(app, networkWaitMs)
                error = fetchAndSave(app, url, config.configToken)
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            if (error != null) {
                Log.w(TAG, "Fetch failed: $error")
                val time = DateFormat.getDateTimeInstance().format(Date())
                app.kioskPrefs().edit().putString(PrefKeys.CONFIG_FETCH_ERROR, "$time: $error").commit()
            }
            val message = error ?: "Config fetched"
            mainHandler.post {
                inFlight.set(false)
                onDone(error == null, message)
            }
        }, "config-fetch").start()
        return true
    }

    /** Returns null on success, or the reason for the failure. */
    private fun fetchAndSave(ctx: Context, url: String, token: String?): String? {
        val text = Net.fetchText(ctx, url, token, MAX_CONFIG_BYTES)
        val check = KioskConfig.checkRemote(text)
        check.notes.forEach { Log.w(TAG, it) }
        if (!check.ok) return check.error
        KioskConfig.saveRemote(ctx, text)
        return null
    }
}

/**
 * Decides when the phone can do work that disturbs Neon Companion.
 *
 * An install of a newer Neon Companion stops the Neon process, and a changed
 * Wi-Fi list from a new remote config can reconnect the network. During a
 * recording or a stream, each of these loses data. A Home press must thus
 * never start them.
 *
 * The rule is one maintenance window for each boot. The window is open from
 * the boot until HomeActivity starts Neon Companion for the first time, and
 * "Refresh config" in the admin menu opens it again. While the window is open,
 * the phone fetches the remote config and installs pinned upgrades, and the
 * kiosk screen waits for them. While it is closed, there is no automatic fetch,
 * and an automatic install only adds a package that is absent, because then
 * there is nothing to stop.
 *
 * The window state is a pref with the boot count of the first Neon start. It
 * must not be process state: Android can stop the cached DPC process at any
 * time, and a new process must not open the window again.
 *
 * All functions run on the main thread and use the application context, so the
 * work does not depend on the HomeActivity instance that was on the screen
 * when it started.
 */
object Maintenance {
    /** Which installs [ensureApks] started. */
    class Started(val dpc: Boolean, val neon: Boolean)

    /** The resumed HomeActivity sets this, to show a new config and a new install state. */
    var onChange: (() -> Unit)? = null

    fun isWindowOpen(ctx: Context): Boolean {
        val prefs = ctx.kioskPrefs()
        return !prefs.contains(PrefKeys.NEON_LAUNCHED_BOOT_COUNT) ||
            prefs.getInt(PrefKeys.NEON_LAUNCHED_BOOT_COUNT, -1) != KioskState.bootCount(ctx)
    }

    /** HomeActivity calls this when it started Neon Companion. */
    fun closeWindow(ctx: Context) {
        // Each bounce calls this. Only the first one in a boot writes.
        if (!isWindowOpen(ctx)) return
        ctx.kioskPrefs().edit().putInt(PrefKeys.NEON_LAUNCHED_BOOT_COUNT, KioskState.bootCount(ctx)).commit()
    }

    /** The automatic work for each start of the kiosk screen. */
    fun onKioskStart(ctx: Context) {
        val app = ctx.applicationContext
        val config = KioskConfig.load(app)
        if (isWindowOpen(app) && ConfigFetcher.isDue(app, config)) {
            val started = ConfigFetcher.start(app, config, waitForNetwork = true) { ok, _ ->
                if (ok) Policy.applyAll(app)
                ensureApks(app)
                onChange?.invoke()
            }
            if (started) return
        }
        // The pins can still change during a fetch. Its completion calls ensureApks.
        if (ConfigFetcher.isRunning) return
        ensureApks(app)
    }

    /**
     * Starts the pinned installs that are necessary and permitted. [force] is
     * for "Refresh config": it permits upgrades also outside the window and
     * ignores the pause after a failed install.
     */
    fun ensureApks(ctx: Context, force: Boolean = false): Started {
        val app = ctx.applicationContext
        val config = KioskConfig.load(app)
        val allowUpgrade = force || isWindowOpen(app)
        val dpc = ApkInstaller.ensure(app, app.packageName, config.dpcApk, null, force, allowUpgrade)
        // A DPC update stops this process, and a Neon download that runs at the
        // same time would be lost. Neon gets its turn after the restart.
        val neon = !ApkInstaller.isRunning(app.packageName) &&
            ApkInstaller.ensure(app, config.neonPackage, config.neonApk, config.neonCertSha256, force, allowUpgrade)
        return Started(dpc, neon)
    }

    /**
     * "Refresh config": fetches the remote config, applies all policies with a
     * forced Wi-Fi apply, and starts the pinned installs. Returns false if a
     * fetch is already active. [onDone] gets the text for the admin menu.
     *
     * It opens the window again. A DPC self-update that starts here stops the
     * process, and the open window lets the restarted kiosk screen continue
     * with the Neon install.
     */
    fun refresh(ctx: Context, onDone: (String) -> Unit): Boolean {
        val app = ctx.applicationContext
        val config = KioskConfig.load(app)
        val finish = { fetchResult: String ->
            Policy.applyAll(app, forceWifi = true)
            val started = ensureApks(app, force = true)
            val installs = when {
                started.dpc -> " A kiosk update started."
                started.neon -> " A Neon Companion install started."
                else -> ""
            }
            onChange?.invoke()
            onDone("$fetchResult Policies and Wi-Fi applied.$installs")
        }
        if (config.configUrl == null) {
            app.kioskPrefs().edit().remove(PrefKeys.NEON_LAUNCHED_BOOT_COUNT).commit()
            finish("No config_url is set.")
            return true
        }
        val started = ConfigFetcher.start(app, config, waitForNetwork = false) { ok, text ->
            finish(if (ok) "Config fetched." else "Fetch failed: $text. The last good config stays active.")
        }
        if (started) app.kioskPrefs().edit().remove(PrefKeys.NEON_LAUNCHED_BOOT_COUNT).commit()
        return started
    }
}
