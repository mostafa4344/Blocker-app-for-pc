# 12 — Device Owner (strong uninstall protection)

There are two levels of removal resistance. The app applies whatever it has.

| Level | How it's set | What it blocks |
|---|---|---|
| **Device Admin** (basic) | The normal in-app enrollment flow asks for it | Warns before admin is turned off; resists casual removal. A determined user can still disable admin in Settings, then uninstall or factory-reset. |
| **Device Owner** (strong) | Provisioned on a **fresh / factory-reset** phone (ADB or QR) | App **cannot be uninstalled**, **factory reset blocked**, **safe-boot blocked**, **no new-user escape**. Only a full reflash/recovery removes it. |

> **Why "fresh phone"?** Android only lets an app become Device Owner when the
> device has **no added accounts** — i.e. right after first boot or a factory
> reset, before a Google account is signed in. This is an Android security rule,
> not a limitation of this app. So Device Owner is a *provisioning-time* choice.

The code is ready: when the app is Device Owner, `AdminPolicy.applyHardening()`
sets `setUninstallBlocked(true)` + the user restrictions automatically (on
provisioning-complete and on admin-enable). On **unlink**, `relaxHardening()`
releases them so the app can be removed — a parent is never stuck with it.

---

## Method A — ADB (recommended; needs a computer + USB cable once)

Best for setting up your own child's phone. Do this on a **factory-reset phone
with no Google account added yet** (skip account setup in the wizard).

1. On the phone: Settings → About phone → tap **Build number** 7× to enable
   Developer options → turn on **USB debugging**.
2. On a computer with the Android platform-tools installed, connect the phone:
   ```bash
   adb install app-debug.apk
   adb shell dpm set-device-owner com.familyguard.child/.admin.GuardDeviceAdminReceiver
   ```
3. You should see `Success: Device owner set...`. Open the app and finish
   enrollment (scan the QR from the parent web app) as usual.

If you get `Not allowed to set the device owner because there are already some
accounts on the device`, the phone isn't fresh — factory-reset it and **don't add
a Google account** before step 2. You can sign in to Google afterwards.

## Method B — QR provisioning (no cable; advanced)

On the very first **"Hi there / Welcome"** setup screen of a factory-reset phone,
tap the screen **6 times** → it opens a QR scanner → scan a provisioning QR. The
QR encodes this JSON:

```json
{
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME":
    "com.familyguard.child/com.familyguard.child.admin.GuardDeviceAdminReceiver",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM":
    "REPLACE_WITH_BASE64URL_SHA256_OF_SIGNING_CERT",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION":
    "https://YOUR_HOST/familyguard-release.apk",
  "android.app.extra.PROVISIONING_SKIP_ENCRYPTION": false,
  "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": true
}
```

Requirements:
- The APK must be hosted at a public HTTPS URL (the phone downloads it during
  provisioning). A signed **release** APK is strongly recommended here.
- `...SIGNATURE_CHECKSUM` is the **base64url, no-padding SHA-256 of the APK's
  signing certificate**. Compute it from your release keystore:
  ```bash
  # get the signer cert SHA-256 (hex), then convert to base64url
  apksigner verify --print-certs familyguard-release.apk
  # or from the keystore:
  keytool -list -v -keystore my-release.jks -alias my-alias
  ```
  Convert the hex SHA-256 to base64url (strip colons, hex→bytes→base64url). Many
  EMM QR generators do this for you if you upload the APK.
- The app already handles the Android 10+ provisioning handshake
  (`ProvisioningActivity` → `GET_PROVISIONING_MODE` returns *fully managed
  device*; `ADMIN_POLICY_COMPLIANCE` applies hardening), so the QR flow completes
  cleanly.

## Compliance note

Device Owner is a legitimate, Play-allowed configuration for **parental control /
EMM** apps, *because the app is transparent*: the child sees the always-on status
notification, the visible launcher icon, and the disclosure screen. Device Owner
must never be used to hide the app or capture private content — that would make it
stalkerware. Keep the disclosure + persistent notification intact (they are, by
design). See docs/03-PLAY-STORE-COMPLIANCE.md.

## Honesty

Even Device Owner is **resistance, not a guarantee**: recovery-mode reflashing or
`fastboot` can wipe any app. The backend treats sustained heartbeat loss as
"protection may have been removed" and surfaces it to the parent — we detect
removal rather than claim it's impossible.
