package org.neonkiosk

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.os.Bundle
import android.os.PersistableBundle

/**
 * The last provisioning step (ADMIN_POLICY_COMPLIANCE). It stores the QR config
 * and applies the policies. It has no UI.
 *
 * It does no network work. The system can stop a provisioning activity during a
 * download, so the APK install and the remote config fetch belong to
 * [HomeActivity].
 */
class PolicyComplianceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val extras = intent.getParcelableExtra(
            DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE,
            PersistableBundle::class.java,
        )
        if (extras != null) KioskConfig.saveQr(this, extras)
        Policy.applyAll(this)
        setResult(RESULT_OK)
        finish()
    }
}
