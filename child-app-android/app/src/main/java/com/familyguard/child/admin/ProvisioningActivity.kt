package com.familyguard.child.admin

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle

/**
 * Handles Device Owner provisioning handshakes (Android 10+), used when the phone
 * is set up as a fully-managed device via QR code or NFC on a fresh / factory-reset
 * device. See docs/12-DEVICE-OWNER.md.
 *
 *   GET_PROVISIONING_MODE   -> we request "fully managed device" mode.
 *   ADMIN_POLICY_COMPLIANCE -> provisioning finished; apply hardening and exit.
 *
 * On older devices or ADB-based owner setup this activity is never invoked; the
 * receiver's onEnabled / onProfileProvisioningComplete still apply the hardening.
 */
class ProvisioningActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent?.action) {
            DevicePolicyManager.ACTION_GET_PROVISIONING_MODE -> {
                val result = Intent().putExtra(
                    DevicePolicyManager.EXTRA_PROVISIONING_MODE,
                    DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE,
                )
                setResult(RESULT_OK, result)
            }
            DevicePolicyManager.ACTION_ADMIN_POLICY_COMPLIANCE -> {
                AdminPolicy.applyHardening(this)
                setResult(RESULT_OK)
            }
            else -> setResult(RESULT_CANCELED)
        }
        finish()
    }
}
