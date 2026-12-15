package org.neonkiosk

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import java.text.DateFormat
import java.util.Date

/**
 * The kiosk screen. The Home button reaches it through
 * [HomeTrampolineActivity]. Its task is the root task of each lock task
 * session.
 *
 * Each time it comes to the front, it applies the policies, starts lock task
 * mode and, after a short countdown, starts Neon Companion in lock task mode.
 * The countdown is the window in which the operator can long-press for admin
 * mode.
 */
class HomeActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = Runnable { tick() }
    private val longPress = Runnable { onLongPress() }
    private val maintenanceChange: () -> Unit = { onMaintenanceChange() }

    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var warningView: TextView
    private lateinit var footerView: TextView
    private lateinit var buttonColumn: LinearLayout
    private lateinit var extendButton: Button
    private lateinit var wifiButton: Button

    private var config = KioskConfig()
    private var resumed = false
    private var owner = false
    private var wasPaused = false
    private var touching = false

    // The long-press opened the PIN pad while the finger was on the Wi-Fi
    // button. The release of that finger must not also open the Wi-Fi screen.
    private var longPressDone = false
    private var warnings = ""
    private var versionText = ""
    private var installing = false
    private var neonNeedsSetup = false
    private var tickCount = 0

    // Both in SystemClock.elapsedRealtime(). 0 means "not active".
    private var bounceDeadlineMs = 0L
    private var launchedAtMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        // Back does nothing on the kiosk screen.
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { }
        versionText = try {
            val info = packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            "Neon Kiosk ${info.versionName} (${info.longVersionCode})"
        } catch (e: PackageManager.NameNotFoundException) {
            "Neon Kiosk"
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Maintenance.onChange = maintenanceChange
        enter()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        // A new instance can already be the listener (relock clears the task).
        if (Maintenance.onChange === maintenanceChange) Maintenance.onChange = null
        touching = false
        // Also cancels a pending bounce: Neon must not start over another screen.
        handler.removeCallbacksAndMessages(null)
        bounceDeadlineMs = 0
        launchedAtMs = 0
    }

    /** The sequence for each start of the kiosk screen. */
    private fun enter() {
        val dpm = getSystemService(DevicePolicyManager::class.java)
        owner = dpm.isDeviceOwnerApp(packageName)
        if (!owner) {
            show("Not provisioned (not device owner)", "", paused = false)
            warningView.text = ""
            footerView.text = versionText
            return
        }
        // One UI starts the HOME activity two times for one Home press (seen
        // on the S25), and this screen then resumes two times in 50 ms. A
        // config change does not depend on this call: it applies by itself.
        val now = SystemClock.elapsedRealtime()
        if (now - lastApplyMs >= APPLY_MIN_INTERVAL_MS) {
            lastApplyMs = now
            Policy.applyAll(this)
        }
        config = KioskConfig.load(this)
        // The fetch and the installs belong to the process, not to this
        // instance. Maintenance tells the resumed instance when they change.
        Maintenance.onKioskStart(this)
        neonNeedsSetup = neonNeedsFirstSetup()
        wasPaused = KioskState.isPaused(this)
        if (!wasPaused) {
            KioskState.endPause(this)
            lock()
        }
        warnings = buildWarnings(dpm)
        bounceDeadlineMs = 0
        launchedAtMs = 0
        tick()
    }

    /** A fetch or "Refresh config" ended. The config and the install state can be new. */
    private fun onMaintenanceChange() {
        if (!resumed || !owner) return
        config = KioskConfig.load(this)
        // An install can have added Neon Companion.
        neonNeedsSetup = neonNeedsFirstSetup()
        warnings = buildWarnings(getSystemService(DevicePolicyManager::class.java))
        tick()
    }

    private fun lock() {
        try {
            // A new lock task session starts here. A Neon task that exists now
            // is not in it: launchNeon explains what that needs.
            val state = getSystemService(ActivityManager::class.java).lockTaskModeState
            if (state == ActivityManager.LOCK_TASK_MODE_NONE) neonTaskCanBeUnlocked = true
            // The DPC task must be the root locked task before Neon starts.
            // KioskState explains why.
            startLockTask()
        } catch (e: RuntimeException) {
            Log.e(TAG, "startLockTask failed", e)
        }
    }

    /** Looks at the current state, shows it, and starts Neon when the countdown ends. */
    private fun tick() {
        handler.removeCallbacks(ticker)
        if (!resumed || !owner) return
        tickCount++
        if (tickCount % FOOTER_REFRESH_TICKS == 1) refreshFooter()
        warningView.text = warnings

        val remaining = KioskState.remainingMs(this)
        if (remaining > 0) {
            wasPaused = true
            bounceDeadlineMs = 0
            val text = if (remaining == KioskState.UNTIL_REBOOT) {
                "Admin mode until reboot"
            } else {
                val seconds = (remaining + 999) / 1000
                "Admin mode, locks again in %02d:%02d".format(seconds / 60, seconds % 60)
            }
            extendButton.visibility = if (remaining == KioskState.UNTIL_REBOOT) View.GONE else View.VISIBLE
            show(text, "", paused = true)
        } else if (wasPaused) {
            // The pause ended while this screen was visible. The alarm can be
            // late, so the screen does the lock sequence itself.
            wasPaused = false
            enter()
            return
        } else {
            tickLocked()
        }
        handler.postDelayed(ticker, TICK_MS)
    }

    private fun tickLocked() {
        val now = SystemClock.elapsedRealtime()
        var dpcRunning = ApkInstaller.isRunning(packageName)
        var neonRunning = ApkInstaller.isRunning(config.neonPackage)
        if (installing && !dpcRunning && !neonRunning) {
            // A run ended. After a kiosk update that failed, Neon still waits
            // for its turn, and nothing else on this screen would start it.
            Maintenance.ensureApks(this)
            warnings = buildWarnings(getSystemService(DevicePolicyManager::class.java))
            dpcRunning = ApkInstaller.isRunning(packageName)
            neonRunning = ApkInstaller.isRunning(config.neonPackage)
        }
        installing = dpcRunning || neonRunning
        val launchIntent = packageManager.getLaunchIntentForPackage(config.neonPackage)
        when {
            // Neon must not start while the APK pins can still change: the
            // install that follows would stop it.
            ConfigFetcher.isRunning -> {
                bounceDeadlineMs = 0
                show("Checking config...", "", paused = false)
            }
            dpcRunning || neonRunning -> {
                bounceDeadlineMs = 0
                val what = if (dpcRunning) "kiosk update" else "Neon Companion"
                val progress = ApkInstaller.progress(if (dpcRunning) packageName else config.neonPackage)
                show("Installing $what...", progress, paused = false)
            }
            launchIntent == null -> {
                bounceDeadlineMs = 0
                show(
                    "Neon Companion not installed",
                    ApkInstaller.lastFailure(this, config.neonPackage).orEmpty(),
                    paused = false,
                )
            }
            touching -> {
                // Touch-down stops the countdown. Touch-up starts it again from the full delay.
                bounceDeadlineMs = 0
                show("Hold for admin mode", "", paused = false)
            }
            neonNeedsSetup -> {
                bounceDeadlineMs = 0
                show(
                    "Neon Companion setup is not complete",
                    "Hold for admin mode. Tap \"Open Neon Companion unlocked\", accept the prompts " +
                        "and sign in. Then press Home and tap \"Lock now\".",
                    paused = false,
                )
            }
            launchedAtMs != 0L && now - launchedAtMs < LAUNCH_GRACE_MS -> {
                show("Starting Neon Companion...", "", paused = false)
            }
            else -> {
                launchedAtMs = 0
                if (bounceDeadlineMs == 0L) bounceDeadlineMs = now + config.bounceDelayS * 1000L
                val left = bounceDeadlineMs - now
                if (left <= 0) {
                    bounceDeadlineMs = 0
                    launchedAtMs = now
                    launchNeon(launchIntent)
                } else {
                    show("Returning to Neon Companion... ${(left + 999) / 1000}", "", paused = false)
                }
            }
        }
    }

    private fun launchNeon(launchIntent: Intent) {
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // The system puts a task in lock task mode only when it starts an
        // activity in it. A Neon task that is already there (from "Open Neon
        // Companion unlocked") would only come to the front and stay unlocked,
        // with Recents available. Thus the first start of each lock task
        // session clears the task, so that its activity starts again. The later
        // starts must not clear it: that would restart the Neon screen at each
        // Home press.
        if (neonTaskCanBeUnlocked) launchIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        // Without this option, a new Neon task would start outside lock task
        // mode, and Recents and Home would work as on an ordinary phone.
        val options = ActivityOptions.makeBasic().setLockTaskEnabled(true).toBundle()
        try {
            startActivity(launchIntent, options)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Neon start failed", e)
            return
        }
        neonTaskCanBeUnlocked = false
        // From here a person can record. The next fetch or upgrade waits for
        // the next boot or for "Refresh config".
        Maintenance.closeWindow(this)
    }

    private fun onLongPress() {
        touching = false
        if (!owner) return
        longPressDone = true
        // No NEW_TASK: AdminActivity must be in this task. Only the root locked
        // task can stop the lock task session.
        startActivity(Intent(this, AdminActivity::class.java))
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                longPressDone = false
                handler.removeCallbacks(longPress)
                handler.postDelayed(longPress, LONG_PRESS_MS)
                tick()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                handler.removeCallbacks(longPress)
                tick()
            }
        }
        return super.dispatchTouchEvent(event)
    }

    /**
     * At its first start, Neon Companion asks for the battery exemption through
     * a Settings dialog. Lock task mode blocks that dialog, and Neon then
     * shows a black screen with no way forward (found on the S25). The
     * exemption is thus the sign that the first start was done outside the
     * kiosk, where the operator also gives the folder access and signs in.
     */
    private fun neonNeedsFirstSetup(): Boolean {
        val neon = config.neonPackage
        val asks = try {
            packageManager
                .getPackageInfo(neon, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
                .requestedPermissions.orEmpty()
                .contains(Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
        // A Neon version that does not ask for the exemption has no such
        // dialog, and the kiosk must not wait for it.
        return asks && !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(neon)
    }

    private fun buildWarnings(dpm: DevicePolicyManager): String {
        val lines = ArrayList<String>()
        config.qrProblem?.let { lines += it }
        if (Build.VERSION.SDK_INT > config.supportedSdkMax) {
            lines += "Android ${Build.VERSION.RELEASE} is not in the supported list"
        }
        try {
            dpm.getPendingSystemUpdate(AdminReceiver.component(this))?.let {
                lines += "System update pending since ${DateFormat.getDateInstance().format(Date(it.receivedTime))}"
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "getPendingSystemUpdate failed", e)
        }
        if (pinFailed(packageName, config.dpcApk)) lines += "The kiosk update failed. See Status in the admin menu"
        if (pinFailed(config.neonPackage, config.neonApk)) {
            lines += "The Neon Companion install failed. See Status in the admin menu"
        }
        return lines.joinToString("\n")
    }

    /** True when [spec] is not installed yet and the last attempt failed. */
    private fun pinFailed(pkg: String, spec: ApkSpec?): Boolean {
        if (spec == null || ApkInstaller.lastFailure(this, pkg) == null) return false
        val installed = ApkInstaller.installedVersion(this, pkg)
        return installed == null || installed < spec.versionCode
    }

    private fun refreshFooter() {
        val ip = Net.ipAddresses(this).firstOrNull() ?: "no network"
        footerView.text = "$versionText  |  IP $ip  |  Long-press 2 s for admin"
    }

    private fun show(status: String, detail: String, paused: Boolean) {
        // The ticker shows the same text several times each second. An equal
        // text must not start a new layout pass.
        if (statusView.text.toString() != status) statusView.text = status
        if (detailView.text.toString() != detail) detailView.text = detail
        val visibility = if (paused) View.VISIBLE else View.GONE
        if (buttonColumn.visibility != visibility) buttonColumn.visibility = visibility
        // In admin mode the operator has the system Wi-Fi panel.
        val wifi = if (config.userWifi && owner && !paused) View.VISIBLE else View.GONE
        if (wifiButton.visibility != wifi) wifiButton.visibility = wifi
    }

    private fun buildUi() {
        val pad = KioskUi.dp(this, 24)
        val root = FrameLayout(this)
        root.setBackgroundColor(KioskUi.BACKGROUND)
        // targetSdk 35 draws the app behind the system bars. Without this
        // padding, the footer would be under the navigation bar.
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad)
            insets
        }

        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.gravity = Gravity.CENTER_HORIZONTAL

        statusView = KioskUi.text(this, 26f, Color.WHITE)
        detailView = KioskUi.text(this, 15f, KioskUi.DIM)
        warningView = KioskUi.text(this, 16f, KioskUi.WARNING)
        column.addView(statusView)
        column.addView(detailView)
        column.addView(warningView)

        buttonColumn = LinearLayout(this)
        buttonColumn.orientation = LinearLayout.VERTICAL
        buttonColumn.visibility = View.GONE
        extendButton = KioskUi.button(this, "Extend") {
            KioskState.extend(this, config.relockAfterS * 1000L)
            tick()
        }
        buttonColumn.addView(extendButton)
        buttonColumn.addView(KioskUi.button(this, "Lock now") { KioskState.relock(this) })
        buttonColumn.addView(
            KioskUi.button(this, "Admin menu") { startActivity(Intent(this, AdminActivity::class.java)) },
        )
        column.addView(buttonColumn)

        // The touch-down on this button stops the countdown, as each touch
        // does, so Neon cannot start between the touch and the tap.
        wifiButton = KioskUi.button(this, "Wi-Fi") {
            // No NEW_TASK, as for AdminActivity: the screen stays in the locked kiosk task.
            if (!longPressDone) startActivity(Intent(this, WifiActivity::class.java))
        }
        wifiButton.minHeight = KioskUi.dp(this, 64)
        wifiButton.minWidth = KioskUi.dp(this, 200)
        wifiButton.visibility = View.GONE
        column.addView(
            wifiButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = KioskUi.dp(this@HomeActivity, 24) },
        )

        root.addView(
            column,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
            ),
        )
        footerView = KioskUi.text(this, 12f, KioskUi.DIM)
        root.addView(
            footerView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM,
            ),
        )
        setContentView(root)
    }

    private companion object {
        // Process state, not instance state: "Lock now" makes a new instance
        // between lock() and launchNeon().
        var neonTaskCanBeUnlocked = false

        const val TAG = "HomeActivity"
        const val TICK_MS = 250L
        const val FOOTER_REFRESH_TICKS = 8
        const val LONG_PRESS_MS = 2_000L

        // If Neon did not come to the front in this time, the start failed, and
        // the countdown starts again.
        const val LAUNCH_GRACE_MS = 5_000L
        const val APPLY_MIN_INTERVAL_MS = 1_000L

        // Process state, in SystemClock.elapsedRealtime(). A relock makes a new instance.
        private var lastApplyMs = -APPLY_MIN_INTERVAL_MS
    }
}

/** View factories that the screens share. The UI has no XML resources. */
internal object KioskUi {
    val BACKGROUND = Color.rgb(16, 16, 20)
    val DIM = Color.rgb(170, 170, 180)
    val WARNING = Color.rgb(255, 179, 0)

    fun dp(ctx: Context, value: Int): Int = (value * ctx.resources.displayMetrics.density).toInt()

    fun text(ctx: Context, sizeSp: Float, color: Int): TextView {
        val view = TextView(ctx)
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        view.setTextColor(color)
        view.gravity = Gravity.CENTER_HORIZONTAL
        view.setPadding(0, dp(ctx, 6), 0, dp(ctx, 6))
        return view
    }

    fun button(ctx: Context, label: String, onClick: () -> Unit): Button {
        val button = Button(ctx)
        button.text = label
        button.isAllCaps = false
        button.setOnClickListener { onClick() }
        return button
    }
}
