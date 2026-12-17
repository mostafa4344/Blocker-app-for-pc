package com.familyguard.child.admin

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.UserManager

/**
 * Removal-resistance hardening, applied when the app holds elevated rights.
 *
 * Two levels exist, and we apply what the current level allows:
 *
 *   Device ADMIN (the enrollment flow asks for this):
 *     - Blocks a normal uninstall path and shows a warning before admin is disabled
 *       (handled by GuardDeviceAdminReceiver.onDisableRequested).
 *     - This is *resistance*, not a guarantee: a determined user can still disable
 *       admin from Settings and then uninstall, or factory-reset.
 *
 *   Device OWNER (provisioned on a fresh / factory-reset device — see
 *   docs/12-DEVICE-OWNER.md). This is the strong mode:
 *     - setUninstallBlocked(true)        -> the app cannot be uninstalled at all
 *     - DISALLOW_FACTORY_RESET           -> no factory reset from Settings
 *     - DISALLOW_SAFE_BOOT               -> can't boot to safe mode to kill it
 *     - DISALLOW_ADD_USER                -> no new-user escape hatch
 *
 * HONESTY (docs/02-SECURITY.md, docs/03-PLAY-STORE-COMPLIANCE.md): even Device
 * Owner can be removed by a full reflash/recovery. We detect silence via heartbeat
 * loss rather than pretending removal is impossible. Everything here is disclosed
 * to the child in the app; this is transparent parental control, not stalkerware.
 */
object AdminPolicy {

    fun dpm(context: Context): DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    fun isAdminActive(context: Context): Boolean =
        dpm(context).isAdminActive(GuardDeviceAdminReceiver.componentName(context))

    fun isDeviceOwner(context: Context): Boolean =
        dpm(context).isDeviceOwnerApp(context.packageName)

    /** Apply the strongest hardening the current rights allow. Safe to call often. */
    fun applyHardening(context: Context) {
        val dpm = dpm(context)
        val admin = GuardDeviceAdminReceiver.componentName(context)
        if (!dpm.isDeviceOwnerApp(context.packageName)) return // admin-only: nothing extra to set

        runCatching { dpm.setUninstallBlocked(admin, context.packageName, true) }
        for (restriction in OWNER_RESTRICTIONS) {
            runCatching { dpm.addUserRestriction(admin, restriction) }
        }
    }

    /**
     * Release owner-level locks so the app CAN be removed — called on unlink, so a
     * parent who stops using the product isn't stuck with an unremovable app.
     */
    fun relaxHardening(context: Context) {
        val dpm = dpm(context)
        val admin = GuardDeviceAdminReceiver.componentName(context)
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        runCatching { dpm.setUninstallBlocked(admin, context.packageName, false) }
        for (restriction in OWNER_RESTRICTIONS) {
            runCatching { dpm.clearUserRestriction(admin, restriction) }
        }
    }

    /** Describe the current protection level (for the transparency screen). */
    fun protectionLevel(context: Context): String = when {
        isDeviceOwner(context) -> "strong"  // owner: uninstall blocked, reset blocked
        isAdminActive(context) -> "basic"   // admin: warns + resists, not guaranteed
        else -> "none"
    }

    private val OWNER_RESTRICTIONS = listOf(
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_ADD_USER,
    )
}
