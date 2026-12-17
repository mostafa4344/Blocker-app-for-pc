# 11 — Firebase / FCM push setup (optional)

Push is a **latency optimisation**, not a requirement. Without it, the child app
already syncs policy + commands on its WorkManager schedule (and immediately after
enrollment). With FCM, a parent's "Lock now" or policy change wakes the phone in
a second or two instead of waiting for the next poll.

The code is already wired on both sides:

- **Android**: `FcmService` is live and the `firebase-messaging` dependency is on
  the classpath, so the app compiles and runs. FCM stays dormant until you add
  `google-services.json` + enable the plugin (below).
- **Backend**: `push-command` sends a data-only wake via the **FCM HTTP v1 API**
  when the `FCM_SERVICE_ACCOUNT` secret is set. If it isn't, it's a silent no-op.

The message is data-only (`{"type":"sync"}`) — it carries nothing sensitive; the
device always re-reads authoritative state from `device-sync` itself.

---

## A. Create a Firebase project (once)

1. Go to <https://console.firebase.google.com> → **Add project** (you can attach it
   to your existing Google/Supabase billing later; the Spark free tier is fine to
   start).
2. In the project, **Add app → Android**.
   - Package name: **`com.familyguard.child`** (must match exactly).
   - Download the generated **`google-services.json`**.

## B. Wire the Android app

1. Put `google-services.json` at **`child-app-android/app/google-services.json`**.
2. In **`child-app-android/app/build.gradle.kts`**, uncomment the plugin line:
   ```kotlin
   plugins {
       id("com.android.application")
       id("org.jetbrains.kotlin.android")
       id("com.google.gms.google-services")   // <-- uncomment this
   }
   ```
3. The project-root `child-app-android/build.gradle.kts` **already** declares
   `id("com.google.gms.google-services") version "4.4.2" apply false`, so there's
   nothing to add there — step 2 (uncommenting it in the app module) is enough.
4. Rebuild the APK (the GitHub Actions **Android APK** workflow does this for you on
   push). FCM is now live on new installs.

> Keep `google-services.json` out of public forks if your project is private info;
> it is not a secret (it's shipped in the APK) but it identifies your Firebase
> project. `.gitignore` already ignores it by default — commit it only to your own
> private repo, or add it in CI as a secret file.

## C. Wire the backend (service account)

The HTTP v1 API authenticates with a **service account**, not the old server key.

1. Firebase console → **Project settings → Service accounts → Generate new private
   key**. This downloads a JSON file (contains `client_email`, `private_key`,
   `project_id`). **This is a god-mode secret — never paste it into chat or commit
   it.**
2. Add it as a Supabase secret for your functions:
   ```bash
   supabase secrets set FCM_SERVICE_ACCOUNT="$(cat your-service-account.json)"
   ```
   Or, in the Supabase dashboard: **Edge Functions → Manage secrets → Add new
   secret**, name `FCM_SERVICE_ACCOUNT`, value = the full JSON (paste the file
   contents).
3. Redeploy `push-command` (or it picks the secret up on next cold start).

That's it. Test by enrolling a device, then pressing **Lock now** in the parent
web app — the phone should react within a couple of seconds.

## Troubleshooting

- **Nothing happens on push, but polling works** → `FCM_SERVICE_ACCOUNT` not set,
  or the device hasn't sent its `push_token` yet (it's sent on the first sync
  after FCM init). Open the child app once after installing the FCM-enabled build.
- **"Default FirebaseApp is not initialized" in logs on the OLD build** → expected
  and harmless before you add `google-services.json`; the app falls back to polling.
- **Token exchange fails** → check the service-account JSON is complete and the
  `project_id` matches the Firebase project your `google-services.json` came from.
