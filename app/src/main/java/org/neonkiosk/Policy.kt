package org.neonkiosk

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.app.admin.FactoryResetProtectionPolicy
import android.app.admin.FreezePeriod
import android.app.admin.SystemUpdatePolicy
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.location.LocationManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import java.time.MonthDay

/**
 * Applies the device policies from the effective config.
 *
 * [applyAll] runs at provisioning, at boot and each time HomeActivity starts,
 * thus also when a person presses Home during a recording or a stream. It must
 * not disturb the phone when nothing changed. Each step therefore reads the
 * current state first and writes only a difference. Where the platform has no
 * getter, the step comment says why a repeated call is safe.
 */
object Policy {
    private const val TAG = "Policy"

    private val lock = Any()

    // setKeyguardDisabled has no getter, and each call writes the lock screen
    // setting and asks the window manager to dismiss the keyguard. The setting
    // stays across reboots, so one successful call for each process is enough.
    private var keyguardDisabledDone = false

    private var sensorsCapabilityLogged = false

    // Main thread only. "package/permission" for each grant of this process.
    private val grantsDone = HashSet<String>()

    fun applyAll(ctx: Context, forceWifi: Boolean = false) {
        val app = ctx.applicationContext
        synchronized(lock) {
            val dpm = app.getSystemService(DevicePolicyManager::class.java)
            if (!dpm.isDeviceOwnerApp(app.packageName)) {
                Log.w(TAG, "Not device owner. No policy applied")
                return
            }
            val admin = AdminReceiver.component(app)
            val config = KioskConfig.load(app)

            step("home") { home(app, dpm, admin) }
            step("lock task packages") { lockTaskPackages(app, dpm, admin, config) }
            step("lock task features") { lockTaskFeatures(dpm, admin) }
            step("keyguard") { keyguard(dpm, admin) }
            step("status bar") { statusBar(app, dpm, admin) }
            step("stay on while plugged in") { stayOnWhilePluggedIn(app, dpm, admin) }
            step("screen off timeout") { screenOffTimeout(app, dpm, admin, config) }
            // Not set on purpose:
            // - DISALLOW_FACTORY_RESET: a recovery reset plus the QR code is the
            //   recovery path for a lost PIN.
            // - DISALLOW_CONFIG_WIFI: the operator changes Wi-Fi in admin mode.
            // - DISALLOW_USB_FILE_TRANSFER: researchers copy recordings through USB.
            val restrictions = dpm.safeUserRestrictions(admin)
            // A debug build that became device owner through adb has no config
            // yet. The default (no adb) would cut the connection that must
            // deliver the first config to DebugConfigReceiver.
            val debuggable = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            val allowAdb = config.allowAdb || (debuggable && !KioskConfig.hasQrConfig(app))
            for ((key, wanted) in listOf(
                UserManager.DISALLOW_SAFE_BOOT to true,
                UserManager.DISALLOW_ADD_USER to true,
                UserManager.DISALLOW_DEBUGGING_FEATURES to !allowAdb,
                UserManager.DISALLOW_MODIFY_ACCOUNTS to !config.allowAccounts,
            )) {
                step("restriction $key") { restriction(dpm, admin, key, wanted, restrictions?.getBoolean(key, false)) }
            }
            step("factory reset protection") { factoryResetProtection(dpm, admin) }
            step("system update policy") { systemUpdatePolicy(dpm, admin, config.updates) }
            step("hidden packages") { hiddenPackages(app, dpm, admin, config) }
            step("neon permissions") { neonPermissions(app, dpm, admin, config.neonPackage) }
            // Without user_wifi the kiosk app has no use for location. The step
            // then does not run at all, and it also takes nothing back: the
            // location setting can be on for Neon Companion or for the operator.
            if (config.userWifi) step("wifi scan access") { wifiScanAccess(app, dpm, admin) }
            step("wifi") { WifiProvisioner.applyIfChanged(app, config.wifi, forceWifi) }
        }
    }

    /** The status bar step alone, for [KioskState.pause]. */
    fun applyStatusBar(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            val dpm = app.getSystemService(DevicePolicyManager::class.java)
            if (!dpm.isDeviceOwnerApp(app.packageName)) return
            step("status bar") { statusBar(app, dpm, AdminReceiver.component(app)) }
        }
    }

    /** One failure must not stop the other steps. Each step writes one log line. */
    private inline fun step(name: String, block: () -> String) {
        try {
            Log.i(TAG, "$name: ${block()}")
        } catch (e: Exception) {
            Log.e(TAG, "$name: failed", e)
        }
    }

    private fun home(app: Context, dpm: DevicePolicyManager, admin: ComponentName): String {
        val home = ComponentName(app, HomeTrampolineActivity::class.java)
        val resolved = app.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
        )?.activityInfo
        // Each addPersistentPreferredActivity call adds one more entry to the
        // stored preferred-activity list, so it must not run on each Home press.
        // This check is correct only because the manifest has a <queries> entry
        // for MAIN + HOME: package visibility would otherwise hide the stock
        // launcher, and the kiosk screen would look like the only HOME.
        if (resolved != null && resolved.packageName == home.packageName && resolved.name == home.className) {
            return "unchanged"
        }
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        dpm.addPersistentPreferredActivity(admin, filter, home)
        return "HomeTrampolineActivity set as the persistent HOME"
    }

    /**
     * The allowlist is the same in kiosk mode and in admin mode. Admin mode
     * leaves lock task mode with stopLockTask() and never removes a package
     * here, because the system terminates the locked tasks of a removed package.
     */
    private fun lockTaskPackages(
        app: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        config: KioskConfig,
    ): String {
        val wanted = (listOf(app.packageName, config.neonPackage) + config.lockTaskExtraPackages).distinct()
        if (dpm.getLockTaskPackages(admin).toSet() == wanted.toSet()) return "unchanged"
        dpm.setLockTaskPackages(admin, wanted.toTypedArray())
        return "set to $wanted"
    }

    private fun lockTaskFeatures(dpm: DevicePolicyManager, admin: ComponentName): String {
        // HOME sends the Home button to HomeActivity. GLOBAL_ACTIONS keeps the
        // power menu, so that the operator can shut down the phone. Without
        // NOTIFICATIONS there is no shade and no quick settings.
        val wanted = DevicePolicyManager.LOCK_TASK_FEATURE_HOME or DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
        if (dpm.getLockTaskFeatures(admin) == wanted) return "unchanged"
        dpm.setLockTaskFeatures(admin, wanted)
        return "set to HOME and GLOBAL_ACTIONS"
    }

    private fun keyguard(dpm: DevicePolicyManager, admin: ComponentName): String {
        if (keyguardDisabledDone) return "unchanged"
        // False means that a screen lock is set. The platform then refuses.
        if (!dpm.setKeyguardDisabled(admin, true)) return "not disabled, the phone has a screen lock"
        keyguardDisabledDone = true
        return "disabled"
    }

    private fun statusBar(app: Context, dpm: DevicePolicyManager, admin: ComponentName): String {
        // In admin mode the operator needs the shade and quick settings.
        val disable = !KioskState.isPaused(app)
        // The getter came with API 34. On API 33 the write goes out each time.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && dpm.isStatusBarDisabled == disable) {
            return "unchanged"
        }
        val accepted = dpm.setStatusBarDisabled(admin, disable)
        return "disabled=$disable accepted=$accepted"
    }

    private fun stayOnWhilePluggedIn(app: Context, dpm: DevicePolicyManager, admin: ComponentName): String {
        // Neon uses the USB-C port, so the phone is not on external power during
        // use. The setting would only keep the screen on while the phone charges
        // on the bench.
        val current = Settings.Global.getInt(app.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, -1)
        if (current == 0) return "unchanged"
        dpm.setGlobalSetting(admin, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, "0")
        return "set to 0"
    }

    private fun screenOffTimeout(
        app: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        config: KioskConfig,
    ): String {
        val wanted = config.screenOffTimeoutS * 1000
        val current = Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, -1)
        if (current == wanted) return "unchanged"
        dpm.setSystemSetting(admin, Settings.System.SCREEN_OFF_TIMEOUT, wanted.toString())
        return "set to $wanted ms"
    }

    private fun DevicePolicyManager.safeUserRestrictions(admin: ComponentName) = try {
        getUserRestrictions(admin)
    } catch (e: Exception) {
        Log.e(TAG, "getUserRestrictions failed", e)
        null
    }

    /** [current] is null when the current state is not known. The step then always writes. */
    private fun restriction(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        key: String,
        wanted: Boolean,
        current: Boolean?,
    ): String {
        if (current == wanted) return "unchanged"
        if (wanted) dpm.addUserRestriction(admin, key) else dpm.clearUserRestriction(admin, key)
        return if (wanted) "added" else "cleared"
    }

    private fun factoryResetProtection(dpm: DevicePolicyManager, admin: ComponentName): String {
        // With FRP off, a recovery-mode reset plus the QR code always works,
        // also when a person added a Google account by mistake.
        try {
            val current = dpm.getFactoryResetProtectionPolicy(admin)
            if (current != null && !current.isFactoryResetProtectionEnabled) return "unchanged"
            dpm.setFactoryResetProtectionPolicy(
                admin,
                FactoryResetProtectionPolicy.Builder()
                    // The builder leaves the account list null when it is not
                    // set, and the policy then fails to parcel (found on the
                    // S25 with Android 16).
                    .setFactoryResetProtectionAccounts(emptyList())
                    .setFactoryResetProtectionEnabled(false)
                    .build(),
            )
            return "disabled"
        } catch (e: UnsupportedOperationException) {
            return "not supported on this phone: ${e.message}"
        }
    }

    /**
     * Platform limits: a postpone policy holds each update for 30 days at most.
     * A freeze period is 90 days at most, and two freeze periods must be at
     * least 60 days apart. The platform rejects other periods.
     */
    private fun systemUpdatePolicy(dpm: DevicePolicyManager, admin: ComponentName, updates: UpdatePolicy): String {
        val current = dpm.systemUpdatePolicy
        if (updates.mode == UpdatePolicy.MODE_NONE) {
            if (current == null) return "unchanged (none)"
            dpm.setSystemUpdatePolicy(admin, null)
            return "cleared"
        }

        val freeze = updates.freeze.map { FreezePeriod(monthDay(it.start), monthDay(it.end)) }
        // Null when the phone has no postpone policy now.
        val currentFreeze = current?.takeIf { it.policyType == SystemUpdatePolicy.TYPE_POSTPONE }?.freezePeriods
        if (currentFreeze != null && samePeriods(currentFreeze, freeze)) {
            return "unchanged (postpone, ${freeze.size} freeze periods)"
        }
        if (freeze.isNotEmpty()) {
            try {
                dpm.setSystemUpdatePolicy(admin, SystemUpdatePolicy.createPostponeInstallPolicy().setFreezePeriods(freeze))
                return "set to postpone with ${freeze.size} freeze periods"
            } catch (e: SystemUpdatePolicy.ValidationFailedException) {
                // A postpone policy without the freeze is better than no policy.
                Log.e(TAG, "The platform rejected the freeze periods: ${e.message}")
            }
        }
        if (currentFreeze != null && currentFreeze.isEmpty()) return "unchanged (postpone, freeze periods rejected)"
        dpm.setSystemUpdatePolicy(admin, SystemUpdatePolicy.createPostponeInstallPolicy())
        return "set to postpone without freeze periods"
    }

    private fun monthDay(mmDd: String): MonthDay =
        MonthDay.of(mmDd.substring(0, 2).toInt(), mmDd.substring(3, 5).toInt())

    private fun samePeriods(a: List<FreezePeriod>, b: List<FreezePeriod>): Boolean =
        a.map { it.start to it.end }.toSet() == b.map { it.start to it.end }.toSet()

    private fun hiddenPackages(
        app: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        config: KioskConfig,
    ): String {
        val prefs = app.kioskPrefs()
        val applied = prefs.getStringSet(PrefKeys.HIDDEN_APPLIED, emptySet()).orEmpty()
        // A config mistake must not hide the kiosk or Neon.
        val wanted = config.hidePackages.filter { it != app.packageName && it != config.neonPackage }.toSet()
        var hidden = 0
        var shown = 0
        for (pkg in wanted) {
            if (dpm.isApplicationHidden(admin, pkg)) continue
            if (dpm.setApplicationHidden(admin, pkg, true)) hidden++ else Log.w(TAG, "Cannot hide $pkg")
        }
        // The applied list is the only record of what this app hid. Without it,
        // an entry that leaves the config would stay hidden.
        for (pkg in applied - wanted) {
            if (!dpm.isApplicationHidden(admin, pkg)) continue
            if (dpm.setApplicationHidden(admin, pkg, false)) shown++ else Log.w(TAG, "Cannot unhide $pkg")
        }
        if (applied != wanted) prefs.edit().putStringSet(PrefKeys.HIDDEN_APPLIED, wanted).apply()
        return if (hidden == 0 && shown == 0) "unchanged" else "hid $hidden, unhid $shown"
    }

    private fun neonPermissions(
        app: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        neonPackage: String,
    ): String {
        val pm = app.packageManager
        val info = try {
            pm.getPackageInfo(neonPackage, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        } catch (e: PackageManager.NameNotFoundException) {
            return "$neonPackage is not installed"
        }
        if (!sensorsCapabilityLogged) {
            // Camera, microphone and location grants depend on this capability.
            Log.i(TAG, "canAdminGrantSensorsPermissions=${dpm.canAdminGrantSensorsPermissions()}")
            sensorsCapabilityLogged = true
        }
        var granted = 0
        var failed = 0
        for (permission in info.requestedPermissions.orEmpty()) {
            val protection = try {
                pm.getPermissionInfo(permission, 0).protection
            } catch (e: PackageManager.NameNotFoundException) {
                continue
            }
            if (protection != PermissionInfo.PROTECTION_DANGEROUS) continue
            val state = dpm.getPermissionGrantState(admin, neonPackage, permission)
            if (state == DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED) continue
            // On the S25, the state of the two location permissions reads as
            // "denied" while Neon is not in the foreground, although the grant
            // is in effect. Without this memo, each Home press would write them
            // again.
            val memo = "$neonPackage/$permission"
            if (memo in grantsDone && pm.checkPermission(permission, neonPackage) == PackageManager.PERMISSION_GRANTED) {
                continue
            }
            val ok = try {
                dpm.setPermissionGrantState(
                    admin, neonPackage, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Grant of $permission failed", e)
                false
            }
            if (ok) {
                granted++
                grantsDone += memo
                Log.d(TAG, "Granted $permission (the state was $state)")
            } else {
                failed++
                Log.w(TAG, "Grant of $permission was refused")
            }
        }
        return if (granted == 0 && failed == 0) "unchanged" else "granted $granted, failed $failed"
    }

    /**
     * Android gives the Wi-Fi scan results, and the name of the connected
     * network, only to an app that holds the location permission, and only
     * while location is on. WifiActivity cannot ask the user for the
     * permission, because lock task mode blocks the system dialog. The kiosk
     * app uses location for nothing else.
     */
    private fun wifiScanAccess(app: Context, dpm: DevicePolicyManager, admin: ComponentName): String {
        // Each permission needs its own grant: the grant of the fine permission
        // does not include the coarse one.
        val missing = listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
            .filter { app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        var refused = 0
        // A provisioning that opted out of sensor permission grants makes each
        // grant throw. This runs on each Home press, so it asks first.
        if (missing.isNotEmpty() && !dpm.canAdminGrantSensorsPermissions()) {
            refused = missing.size
            Log.w(TAG, "This device owner cannot grant location permissions. WifiActivity cannot list networks")
        } else {
            for (permission in missing) {
                val ok = try {
                    dpm.setPermissionGrantState(
                        admin, app.packageName, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Grant of $permission to the kiosk app failed", e)
                    false
                }
                // The result of the call is not the proof: a refusal can also come back as true.
                if (!ok || app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    refused++
                    Log.w(TAG, "Grant of $permission to the kiosk app was refused. WifiActivity cannot list networks")
                }
            }
        }
        val permissions = when {
            missing.isEmpty() -> "permission unchanged"
            refused == 0 -> "permission granted"
            else -> "permission refused"
        }
        if (app.getSystemService(LocationManager::class.java).isLocationEnabled) return "$permissions, location unchanged"
        dpm.setLocationEnabled(admin, true)
        return "$permissions, location turned on"
    }
}
