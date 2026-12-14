package org.neonkiosk

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug builds only. Two actions from adb:
 *
 * Store a config as the QR config:
 *
 *     adb shell am broadcast -a org.neonkiosk.DEBUG_SET_CONFIG \
 *         -n <appId>/org.neonkiosk.DebugConfigReceiver --es config '<json>'
 *
 * Give up device owner, so that a test phone does not need a factory reset:
 *
 *     adb shell am broadcast -a org.neonkiosk.DEBUG_RELEASE_OWNER \
 *         -n <appId>/org.neonkiosk.DebugConfigReceiver
 *
 * The manifest protects the receiver with android.permission.DUMP, which only
 * the adb shell and the system hold. A config with `allow_adb: false` thus
 * also closes this way out.
 */
class DebugConfigReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SET_CONFIG -> setConfig(context, intent)
            ACTION_RELEASE_OWNER -> releaseOwner(context)
        }
    }

    private fun setConfig(context: Context, intent: Intent) {
        val json = intent.getStringExtra(KioskConfig.EXTRAS_KEY)
        if (json == null) {
            Log.w(TAG, "No '${KioskConfig.EXTRAS_KEY}' string extra")
            return
        }
        KioskConfig.saveQrJson(context, json)
        Policy.applyAll(context)
    }

    private fun releaseOwner(context: Context) {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            Log.w(TAG, "Not device owner")
            return
        }
        val admin = AdminReceiver.component(context)
        val prefs = context.kioskPrefs()
        // The system removes the restrictions, the lock task allowlist and the
        // update policy together with the owner. These four stay, and after the
        // release no app has the right to undo them.
        undo("unhide packages") {
            for (pkg in prefs.getStringSet(PrefKeys.HIDDEN_APPLIED, emptySet()).orEmpty()) {
                dpm.setApplicationHidden(admin, pkg, false)
            }
        }
        undo("keyguard") { dpm.setKeyguardDisabled(admin, false) }
        undo("status bar") { dpm.setStatusBarDisabled(admin, false) }
        undo("home") { dpm.clearPackagePersistentPreferredActivities(admin, context.packageName) }
        // A later test must start from the state of a new phone.
        prefs.edit().clear().commit()
        @Suppress("DEPRECATION")
        dpm.clearDeviceOwnerApp(context.packageName)
        undo("active admin") { dpm.removeActiveAdmin(admin) }
        Log.i(TAG, "Device owner released")
    }

    private inline fun undo(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Release, $name: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "DebugConfigReceiver"
        const val ACTION_SET_CONFIG = "org.neonkiosk.DEBUG_SET_CONFIG"
        const val ACTION_RELEASE_OWNER = "org.neonkiosk.DEBUG_RELEASE_OWNER"
    }
}
