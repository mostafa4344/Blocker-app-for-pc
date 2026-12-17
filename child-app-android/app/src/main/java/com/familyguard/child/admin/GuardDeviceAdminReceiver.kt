package com.familyguard.child.admin

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import com.familyguard.child.service.GuardForegroundService
import com.familyguard.child.work.SyncWorker

/**
 * Device Admin receiver — the hook that provides removal resistance.
 *
 * When the app is a Device Admin (and, ideally, Device Owner), Android blocks a
 * normal uninstall and warns before the admin is disabled. We also show a clear
 * reason to the child when disabling is requested.
 *
 * HONESTY: this is resistance, not a guarantee. Factory reset / recovery /
 * reflash can still remove the app. The backend detects removal via heartbeat
 * loss ("device went silent") rather than pretending it is impossible.
 * See docs/02-SECURITY.md and docs/03-PLAY-STORE-COMPLIANCE.md.
 */
class GuardDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        // Admin granted — make sure the persistent status service is running and
        // apply the strongest hardening our rights allow (owner-level if provisioned).
        val svc = Intent(context, GuardForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svc)
        else context.startService(svc)
        AdminPolicy.applyHardening(context)
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        // Shown to the user before they can disable admin. Keep it honest + calm.
        return context.getString(com.familyguard.child.R.string.admin_disable_warning)
    }

    override fun onDisabled(context: Context, intent: Intent) {
        // Admin removed. Nudge a sync so the backend's last_seen reflects the change
        // promptly; sustained silence is what surfaces "protection removed" to the
        // parent (heartbeat-loss detection — see docs/02-SECURITY.md).
        runCatching { SyncWorker.syncNow(context) }
    }

    /** Device Owner provisioning finished (QR / ADB). Lock things down immediately. */
    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        AdminPolicy.applyHardening(context)
        val svc = Intent(context, GuardForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svc)
        else context.startService(svc)
    }

    companion object {
        fun componentName(context: Context) =
            ComponentName(context, GuardDeviceAdminReceiver::class.java)
    }
}
