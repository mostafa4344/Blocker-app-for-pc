package com.familyguard.child.work

import com.familyguard.child.net.SecureStore
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Low-latency "sync now" wake via Firebase Cloud Messaging.
 *
 * The server (push-command Edge Function) sends a DATA-ONLY message like
 * {"type":"sync"} when the parent changes a policy or sends a command. It carries
 * nothing sensitive — it is only a nudge; the device still re-reads the
 * authoritative policy/commands from device-sync itself. Without FCM the device
 * still syncs on its WorkManager schedule, so this is a latency optimisation, not
 * a correctness requirement.
 *
 * REQUIRES Firebase to be configured (see docs/11-FIREBASE-SETUP.md):
 *   - app/google-services.json present
 *   - the `com.google.gms.google-services` plugin enabled in build.gradle.kts
 * Until then the firebase-messaging dependency is on the classpath (so this
 * compiles) but FirebaseApp does not initialise, so no messages are delivered and
 * the app falls back to polling. This is intentional and harmless.
 */
class FcmService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        when (message.data["type"]) {
            "sync", "policy_updated", "command" -> SyncWorker.syncNow(applicationContext)
            else -> SyncWorker.syncNow(applicationContext)
        }
    }

    override fun onNewToken(token: String) {
        // Persist it; the next device-sync sends it as status.push_token, so the
        // push-command function can target this device.
        val store = SecureStore(applicationContext)
        store.pushToken = token
        if (store.isEnrolled) SyncWorker.syncNow(applicationContext)
    }
}
