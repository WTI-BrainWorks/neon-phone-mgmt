package org.neonkiosk

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.app.admin.SystemUpdatePolicy
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date

/**
 * Admin mode: the PIN pad, then the admin menu.
 *
 * This activity must stay in the HomeActivity task (no taskAffinity, no
 * NEW_TASK), because stopLockTask() works only from the root locked task.
 *
 * It has no lock-again deadline of its own. That deadline is in [KioskState]
 * only.
 */
class AdminActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val idleFinish = Runnable { finish() }
    private val lockoutTicker = Runnable { updateLockout() }

    private lateinit var content: LinearLayout

    private var config = KioskConfig()
    // True until the operator gives the correct PIN, and again after each onStop.
    private var needPin = true
    private var started = false

    // busy: a PIN check or a PIN hash runs on a background thread.
    private var busy = false
    private var fetching = false

    // PIN pad views. They exist only while the PIN pad is on the screen.
    private var pinField: EditText? = null
    private var pinButton: Button? = null
    private var pinMessage: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = KioskUi.dp(this, 24)
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(KioskUi.BACKGROUND)
        scroll.isFillViewport = true
        // targetSdk 35 draws behind the system bars, and the keyboard no longer
        // resizes the window. The padding keeps the PIN field above both.
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
            )
            view.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad)
            insets
        }
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        config = KioskConfig.load(this)
        // onPause stopped the lockout ticker. A PIN pad that is still on the
        // screen (no onStop between) only needs the ticker again.
        if (needPin && pinField == null) showPinPad() else updateLockout()
        restartIdleTimer()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(idleFinish)
        handler.removeCallbacks(lockoutTicker)
    }

    override fun onStart() {
        super.onStart()
        started = true
    }

    override fun onStop() {
        super.onStop()
        started = false
        // A return to this activity always asks for the PIN again. The views
        // go away now, so that the menu is not visible for a moment at the return.
        needPin = true
        clear()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        restartIdleTimer()
    }

    private fun restartIdleTimer() {
        handler.removeCallbacks(idleFinish)
        handler.postDelayed(idleFinish, IDLE_FINISH_MS)
    }

    // ---- PIN pad ----

    private fun showPinPad() {
        needPin = true
        clear()
        content.addView(KioskUi.text(this, 22f, Color.WHITE).apply { text = "Admin PIN" })
        val field = pinInput("PIN")
        val message = KioskUi.text(this, 15f, KioskUi.WARNING)
        val button = KioskUi.button(this, "OK") { submitPin() }
        field.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) submitPin()
            true
        }
        content.addView(field)
        content.addView(button)
        content.addView(message)
        content.addView(KioskUi.button(this, "Cancel") { finish() })
        pinField = field
        pinButton = button
        pinMessage = message
        if (KioskConfig.effectivePinHash(this) == null) {
            // With no PIN hash there is nothing to check a PIN against. The menu
            // stays closed. A new provisioning with a correct QR code is the fix.
            field.isEnabled = false
            button.isEnabled = false
            message.text = "No PIN is set in the config. Admin mode is not available."
            return
        }
        field.requestFocus()
        field.post { field.windowInsetsController?.show(WindowInsets.Type.ime()) }
        updateLockout()
    }

    /** Shows "Locked for N s" and keeps the PIN pad disabled during a lockout. */
    private fun updateLockout() {
        handler.removeCallbacks(lockoutTicker)
        val field = pinField ?: return
        val remaining = PinLockout.remainingMs(this)
        val locked = remaining > 0
        field.isEnabled = !locked && !busy
        pinButton?.isEnabled = !locked && !busy
        if (locked) {
            pinMessage?.text = "Locked for ${(remaining + 999) / 1000} s"
            handler.postDelayed(lockoutTicker, 1_000)
        } else if (pinMessage?.text?.startsWith("Locked") == true) {
            pinMessage?.text = ""
        }
    }

    private fun submitPin() {
        val field = pinField ?: return
        if (busy || PinLockout.remainingMs(this) > 0) return
        val pin = field.text.toString()
        if (pin.isEmpty()) return
        val stored = KioskConfig.effectivePinHash(this) ?: return
        busy = true
        field.isEnabled = false
        pinButton?.isEnabled = false
        pinMessage?.text = "Checking..."
        // PBKDF2 with 200,000 iterations takes too long for the main thread.
        Thread({
            val ok = Pin.verify(pin, stored)
            runOnUiThread { onPinChecked(ok) }
        }, "pin-verify").start()
    }

    private fun onPinChecked(ok: Boolean) {
        busy = false
        // Before the checks below: if a person could cancel the count of a wrong
        // PIN with the Back button, the rate limit would have no effect.
        if (ok) PinLockout.recordSuccess(this) else PinLockout.recordFailure(this)
        if (isFinishing || isDestroyed) return
        if (ok) {
            // The check ended after the activity left the screen. The PIN pad
            // comes again at the return.
            if (!started) return
            pinField?.windowInsetsController?.hide(WindowInsets.Type.ime())
            needPin = false
            showMenu(null)
            return
        }
        pinField?.setText("")
        pinMessage?.text = "Wrong PIN"
        updateLockout()
    }

    // ---- Menu ----

    private fun showMenu(message: String?) {
        // A background result (config fetch, PIN hash) can arrive after onStop.
        // It must not put the menu in front of the PIN pad.
        if (needPin) return
        clear()
        content.addView(KioskUi.text(this, 22f, Color.WHITE).apply { text = "Admin menu" })
        content.addView(
            KioskUi.text(this, 15f, KioskUi.WARNING).apply {
                text = "An action that leaves the kiosk closes Neon Companion. Stop the recording first."
            },
        )
        if (message != null) content.addView(KioskUi.text(this, 15f, Color.WHITE).apply { text = message })

        content.addView(
            KioskUi.button(this, "Wi-Fi") {
                // The panel first. The Wi-Fi settings are for a phone that has no panel.
                leaveKiosk(Intent(Settings.Panel.ACTION_WIFI), Intent(Settings.ACTION_WIFI_SETTINGS))
            },
        )
        content.addView(KioskUi.button(this, "Open Neon Companion unlocked") { openNeonUnlocked() })
        content.addView(
            KioskUi.button(this, "Neon app info") {
                leaveKiosk(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${config.neonPackage}")),
                )
            },
        )
        content.addView(KioskUi.button(this, "Full Settings") { leaveKiosk(Intent(Settings.ACTION_SETTINGS)) })
        content.addView(KioskUi.button(this, "Refresh config") { refreshConfig() })
        content.addView(
            KioskUi.button(this, "Exit kiosk until reboot") {
                KioskState.pause(this, KioskState.UNTIL_REBOOT)
                finish()
            },
        )
        content.addView(KioskUi.button(this, "Change PIN") { showChangePin(null) })
        content.addView(KioskUi.button(this, "Status") { showStatus() })
        content.addView(KioskUi.button(this, "Lock now") { KioskState.relock(this) })
    }

    /**
     * Leaves lock task mode and starts the first of [candidates] that the phone
     * can show.
     *
     * The target is resolved before the pause. The pause stops lock task mode,
     * and the system then closes Neon Companion. That must not occur for an
     * action that cannot start.
     *
     * The pause comes before the start: the system blocks the start of a
     * package that is not on the allowlist while lock task mode is active.
     *
     * Returns true if the target started.
     */
    private fun leaveKiosk(vararg candidates: Intent): Boolean {
        val target = candidates.firstOrNull {
            packageManager.resolveActivity(
                it, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            ) != null
        }
        if (target == null) {
            showMenu("This phone has no screen for that action.")
            return false
        }
        KioskState.pause(this, config.relockAfterS * 1000L)
        try {
            // NEW_TASK: the target must not join the DPC task, which the kiosk
            // screen clears.
            startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            showMenu("This phone has no screen for that action.")
            return false
        } catch (e: SecurityException) {
            showMenu("The phone did not permit that action.")
            return false
        }
        // The kiosk screen with the admin-mode countdown is what Home shows next.
        finish()
        return true
    }

    private fun openNeonUnlocked() {
        val launch = packageManager.getLaunchIntentForPackage(config.neonPackage)
        if (launch == null) {
            showMenu("Neon Companion is not installed.")
            return
        }
        // No lock task option here: Neon starts as an ordinary task, for
        // sign-in and debugging.
        // A person can record in this Neon too, so this start also closes the
        // maintenance window. Without it, a Home press before the first bounce
        // of a boot could still start an upgrade that stops Neon.
        if (leaveKiosk(launch)) Maintenance.closeWindow(this)
    }

    /** Does not leave the kiosk. The work is in [Maintenance], which does not need this activity. */
    private fun refreshConfig() {
        if (fetching) return
        // Before the call: with no config_url, the result arrives during the call.
        fetching = true
        showMenu("Fetching the config...")
        val started = Maintenance.refresh(this) { message ->
            fetching = false
            if (!isFinishing && !isDestroyed) {
                config = KioskConfig.load(this)
                showMenu(message)
            }
        }
        if (!started) {
            fetching = false
            showMenu("A config fetch is already active. Try again.")
        }
    }

    // ---- Change PIN ----

    /** Does not leave the kiosk. */
    private fun showChangePin(message: String?) {
        clear()
        content.addView(KioskUi.text(this, 22f, Color.WHITE).apply { text = "Change PIN" })
        content.addView(
            KioskUi.text(this, 15f, KioskUi.DIM).apply {
                text = "${Pin.MIN_DIGITS} to ${Pin.MAX_DIGITS} digits. Write the new PIN in the lab password manager."
            },
        )
        val first = pinInput("New PIN")
        val second = pinInput("New PIN again")
        content.addView(first)
        content.addView(second)
        if (message != null) content.addView(KioskUi.text(this, 15f, KioskUi.WARNING).apply { text = message })
        content.addView(
            KioskUi.button(this, "Save") {
                val pin = first.text.toString()
                when {
                    busy -> Unit
                    pin != second.text.toString() -> showChangePin("The two entries are different.")
                    !Pin.isAcceptablePin(pin) -> showChangePin("Use ${Pin.MIN_DIGITS} to ${Pin.MAX_DIGITS} digits.")
                    else -> saveNewPin(pin)
                }
            },
        )
        content.addView(KioskUi.button(this, "Back") { showMenu(null) })
        first.requestFocus()
    }

    private fun saveNewPin(pin: String) {
        busy = true
        val app = applicationContext
        Thread({
            val hash = Pin.hash(pin)
            KioskConfig.saveLocalPinHash(app, hash)
            runOnUiThread {
                busy = false
                if (!isFinishing && !isDestroyed) showMenu("The PIN is changed.")
            }
        }, "pin-hash").start()
    }

    // ---- Status ----

    private fun showStatus() {
        clear()
        content.addView(KioskUi.text(this, 22f, Color.WHITE).apply { text = "Status" })
        content.addView(
            KioskUi.text(this, 14f, Color.WHITE).apply {
                gravity = Gravity.START
                setTextIsSelectable(true)
                text = statusText()
            },
        )
        content.addView(KioskUi.button(this, "Back") { showMenu(null) })
    }

    private fun statusText(): String {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        val prefs = kioskPrefs()
        val dateTime = DateFormat.getDateTimeInstance()
        val lines = ArrayList<String>()

        lines += "Kiosk app: ${versionLabel(packageName) ?: "unknown"}, " +
            if (dpm.isDeviceOwnerApp(packageName)) "device owner" else "NOT device owner"
        lines += "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), security patch ${Build.VERSION.SECURITY_PATCH}"
        lines += "Supported API level maximum: ${config.supportedSdkMax}"

        val pending = try {
            dpm.getPendingSystemUpdate(AdminReceiver.component(this))
        } catch (e: RuntimeException) {
            null
        }
        lines += "Pending system update: " +
            (pending?.let { "since ${dateTime.format(Date(it.receivedTime))}" } ?: "none")
        lines += "Update policy in the config: ${config.updates.mode}, " +
            "freeze ${config.updates.freeze.joinToString { "${it.start} to ${it.end}" }.ifEmpty { "none" }}"
        lines += "Update policy on the phone: " + try {
            describePolicy(dpm.systemUpdatePolicy)
        } catch (e: RuntimeException) {
            "not available"
        }

        lines += "Neon Companion (${config.neonPackage}): " +
            (versionLabel(config.neonPackage) ?: "not installed") +
            (config.neonApk?.let { ", pin ${it.versionCode}" } ?: ", no pin")
        lines += "Last install result, Neon Companion: ${ApkInstaller.lastResult(this, config.neonPackage) ?: "none"}"
        lines += "Last install result, kiosk app: ${ApkInstaller.lastResult(this, packageName) ?: "none"}" +
            (config.dpcApk?.let { " (pin ${it.versionCode})" } ?: "")

        lines += "Config source: " + when {
            !KioskConfig.hasQrConfig(this) -> "none (defaults)"
            config.remoteActive -> "QR code and remote config"
            else -> "QR code only"
        }
        config.qrProblem?.let { lines += "Config problem: $it" }
        lines += "Remote config URL: ${config.configUrl ?: "not set"}"
        val fetched = prefs.getLong(PrefKeys.CONFIG_FETCH_WALL_MS, 0)
        lines += "Last good remote fetch: ${if (fetched == 0L) "never" else dateTime.format(Date(fetched))}"
        prefs.getString(PrefKeys.CONFIG_FETCH_ERROR, null)?.let { lines += "Last fetch error: $it" }
        lines += "PIN: ${if (prefs.contains(PrefKeys.PIN_HASH_LOCAL)) "changed on this phone" else "from the QR code"}"

        lines += "IP addresses: ${Net.ipAddresses(this).joinToString().ifEmpty { "no network" }}"
        val remaining = KioskState.remainingMs(this)
        lines += "Kiosk: " + when (remaining) {
            0L -> "locked"
            KioskState.UNTIL_REBOOT -> "admin mode until reboot"
            else -> "admin mode for ${(remaining + 999) / 1000} s more"
        }
        return lines.joinToString("\n\n")
    }

    /** "name (code)", or null when the package is not installed. */
    private fun versionLabel(pkg: String): String? = try {
        val info = packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        "${info.versionName} (${info.longVersionCode})"
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun describePolicy(policy: SystemUpdatePolicy?): String {
        if (policy == null) return "none (the system installs updates as usual)"
        val type = when (policy.policyType) {
            SystemUpdatePolicy.TYPE_POSTPONE -> "postpone"
            SystemUpdatePolicy.TYPE_INSTALL_WINDOWED -> "windowed"
            SystemUpdatePolicy.TYPE_INSTALL_AUTOMATIC -> "automatic"
            else -> "type ${policy.policyType}"
        }
        val freeze = policy.freezePeriods.joinToString { "${it.start} to ${it.end}" }.ifEmpty { "none" }
        return "$type, freeze $freeze"
    }

    // ---- Views ----

    private fun clear() {
        handler.removeCallbacks(lockoutTicker)
        pinField = null
        pinButton = null
        pinMessage = null
        content.removeAllViews()
    }

    private fun pinInput(hint: String): EditText {
        val field = EditText(this)
        field.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        field.imeOptions = EditorInfo.IME_ACTION_DONE
        field.hint = hint
        field.setTextColor(Color.WHITE)
        field.setHintTextColor(KioskUi.DIM)
        field.gravity = Gravity.CENTER_HORIZONTAL
        // Typing goes to the keyboard window, so onUserInteraction does not see it.
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = restartIdleTimer()
        })
        return field
    }

    private companion object {
        const val IDLE_FINISH_MS = 60_000L
    }
}

/**
 * The PIN rate limit. After 5 wrong PINs in sequence, the PIN pad locks for
 * 30 s x 2^(n-5), with a maximum of 1 h.
 *
 * The end of a lockout is in SystemClock.elapsedRealtime() together with the
 * boot count. A person could move a wall-clock deadline with the date setting.
 * Elapsed time starts again at zero after a reboot, so a lockout from an
 * earlier boot starts again in full. Thus a reboot does not clear a lockout.
 */
internal object PinLockout {
    fun remainingMs(ctx: Context): Long {
        val prefs = ctx.kioskPrefs()
        val until = prefs.getLong(PrefKeys.LOCKOUT_UNTIL_ELAPSED_MS, 0)
        if (until == 0L) return 0
        val now = SystemClock.elapsedRealtime()
        val boot = KioskState.bootCount(ctx)
        if (prefs.getInt(PrefKeys.LOCKOUT_BOOT_COUNT, -1) != boot) {
            val duration = Pin.lockoutMs(prefs.getInt(PrefKeys.PIN_FAILURES, Pin.LOCKOUT_THRESHOLD))
                .coerceAtLeast(Pin.lockoutMs(Pin.LOCKOUT_THRESHOLD))
            prefs.edit()
                .putInt(PrefKeys.LOCKOUT_BOOT_COUNT, boot)
                .putLong(PrefKeys.LOCKOUT_UNTIL_ELAPSED_MS, now + duration)
                .commit()
            return duration
        }
        val remaining = until - now
        if (remaining > 0) return remaining
        // The lockout ended in this boot. Without this, a later reboot would
        // start it again.
        prefs.edit()
            .remove(PrefKeys.LOCKOUT_BOOT_COUNT)
            .remove(PrefKeys.LOCKOUT_UNTIL_ELAPSED_MS)
            .commit()
        return 0
    }

    fun recordFailure(ctx: Context) {
        val prefs = ctx.kioskPrefs()
        val failures = prefs.getInt(PrefKeys.PIN_FAILURES, 0) + 1
        val editor = prefs.edit().putInt(PrefKeys.PIN_FAILURES, failures)
        val duration = Pin.lockoutMs(failures)
        if (duration > 0) {
            editor.putInt(PrefKeys.LOCKOUT_BOOT_COUNT, KioskState.bootCount(ctx))
            editor.putLong(PrefKeys.LOCKOUT_UNTIL_ELAPSED_MS, SystemClock.elapsedRealtime() + duration)
        }
        editor.commit()
    }

    fun recordSuccess(ctx: Context) {
        ctx.kioskPrefs().edit()
            .remove(PrefKeys.PIN_FAILURES)
            .remove(PrefKeys.LOCKOUT_BOOT_COUNT)
            .remove(PrefKeys.LOCKOUT_UNTIL_ELAPSED_MS)
            .commit()
    }
}
