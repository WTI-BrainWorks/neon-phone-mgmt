package org.neonkiosk

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context

/**
 * The device admin component that the provisioning QR code names.
 *
 * It has no callbacks on purpose. With minSdk 33, provisioning goes through
 * [PolicyComplianceActivity] only, so onProfileProvisioningComplete has no
 * function here.
 */
class AdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun component(ctx: Context) = ComponentName(ctx, AdminReceiver::class.java)
    }
}
