package org.neonkiosk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Applies the policies after a boot and after a DPC self-update.
 *
 * The pause state does not depend on this receiver. A reboot ends admin mode
 * through the boot count in [KioskState.isPaused], also if this broadcast
 * arrives late.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            // HomeActivity is the persistent HOME. It starts by itself, and it
            // can start before this broadcast arrives.
            Intent.ACTION_BOOT_COMPLETED -> Policy.applyAll(context)
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // The update stopped the DPC process and its task. Nothing else
                // brings the kiosk screen back.
                Policy.applyAll(context)
                try {
                    context.startActivity(KioskState.kioskIntent(context))
                } catch (e: RuntimeException) {
                    Log.w(TAG, "HomeActivity start after the update failed", e)
                }
            }
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
    }
}
