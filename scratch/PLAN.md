# Neon Kiosk: implementation plan

A minimal Android device-owner app (DPC) that turns a Samsung Galaxy S25 into a
single-purpose Neon Companion device. An operator provisions the phone with a
printed QR code. A person who has never used Android management must be able to
provision a phone again from the documentation.

Current state: the scaffold zip is unpacked to the repo root and removed. M0 to M2 are done, and M4 is in progress (§11a).
---

## 1. Goals and non-goals

**Goals**
- Provision with no host tools: factory reset, tap the welcome screen 6 times, scan the QR code.
- Run Neon Companion (`com.pupillabs.neoncomp`) in lock task mode. The Home button shows the kiosk screen for a short time, then returns to Neon.
- A PIN-protected admin mode for Wi-Fi changes, maintenance and troubleshooting. Admin mode locks again automatically.
- Delay OS updates as far as the platform permits, and show the operator when an update is pending or when the phone runs an unsupported Android version. The platform does not permit an indefinite block (see §6.5 step 10).
- Install a pinned Neon Companion APK, so the phone needs no Google account.
- Keep the recovery path (recovery-mode reset, then QR) free of factory reset protection (FRP), also when a person adds a Google account by mistake.
- Update the DPC on provisioned phones without a factory reset.
- Everything necessary to provision a phone is in this repo plus the secrets in the lab password manager (§4, "Security model").

**Non-goals**
- An MDM server, remote management or a fleet dashboard.
- Managed Google Play or EMM registration.
- Rooting or custom firmware.

## 2. Constraints

- **No runtime dependencies** other than the Android platform and the Kotlin stdlib. No AndroidX and no WorkManager.
- **Test-only dependencies are permitted:** `junit:junit` and `org.json:json`. The platform `org.json` classes are stubs in local JVM tests, so `KioskConfig` parsing cannot be tested without the second one.
- `minSdk 33`, `targetSdk/compileSdk 35`. Pupil Labs lists Android 15, 16 and 17 as supported on the S25.
- After a phone is provisioned, the **`applicationId` and the signing key are permanent**. Set `applicationId` in `gradle.properties` before the first real provisioning.
- `Policy.applyAll()` runs at provisioning, at boot and each time HomeActivity starts. It must be **idempotent and free of side effects when nothing changed**. A Home press during a recording or a stream must not touch the network configuration.
- **Maintenance window.** An install of a newer Neon Companion stops the running app, and a changed Wi-Fi list can reconnect the network. Thus automatic remote fetches and automatic upgrades run only in the maintenance window: from boot until HomeActivity starts Neon Companion for the first time in that boot. "Refresh config" opens the window again. Outside the window, a Home press never fetches and never replaces an installed package. A package that is absent can be installed at any time.
- All deadlines (pause, PIN lockout, "fetched since boot") use `SystemClock.elapsedRealtime()` together with `Settings.Global.BOOT_COUNT`. Wall-clock time is not reliable: the clock of a new phone jumps at the first NTP sync.

## 3. File layout (target)

```
<repo root>/
├── README.md                       (operator tasks; see §9)
├── docs/reference.md               (config keys, QR payload, tool; see §9)
├── scratch/PLAN.md                 (this file)
├── settings.gradle.kts, build.gradle.kts, gradle.properties
├── gradlew, gradlew.bat, gradle/wrapper/   (committed)
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── res/xml/device_admin.xml
│       │   └── java/org/neonkiosk/
│       │       ├── AdminReceiver.kt
│       │       ├── ProvisioningModeActivity.kt
│       │       ├── PolicyComplianceActivity.kt
│       │       ├── KioskConfig.kt
│       │       ├── Policy.kt
│       │       ├── Pin.kt
│       │       ├── WifiProvisioner.kt
│       │       ├── ApkInstaller.kt       (+ InstallResultReceiver)
│       │       ├── HomeActivity.kt
│       │       ├── AdminActivity.kt
│       │       ├── WifiActivity.kt
│       │       ├── KioskState.kt         (pause state + RelockReceiver)
│       │       └── BootReceiver.kt
│       ├── debug/
│       │   ├── AndroidManifest.xml
│       │   └── java/org/neonkiosk/DebugConfigReceiver.kt
│       └── test/java/org/neonkiosk/      (PinTest, KioskConfigTest)
├── config/
│   ├── kiosk.example.json
│   ├── remote.example.json
│   └── .gitignore                  (ignore everything except the examples)
├── tools/
│   └── kioskqr.py                  (hash PIN, build QR JSON, render PNG)
└── .github/workflows/build.yml
```

## 4. Config schema

There are two config sources:

- **QR config.** A JSON string under the key `config` in the provisioning
  admin-extras bundle. The admin extras carry only flat primitive values
  reliably, so the config is a string and not a nested object. The DPC stores it
  in SharedPreferences as `config_qr_json`. It never changes after provisioning.
- **Remote config (optional).** A JSON file that the DPC fetches from
  `config_url`. The DPC stores the last good copy as `config_remote_json`.

```jsonc
{
  "schema": 1,

  // QR-only keys. The DPC ignores these keys in the remote config.
  "pin_hash": "pbkdf2-sha256$200000$<salt b64>$<hash b64>",   // from tools/kioskqr.py hash-pin
  "neon_package": "com.pupillabs.neoncomp",
  "neon_cert_sha256": "<hex>",                   // signing certificate of Neon Companion; mandatory for neon_apk
  "config_url": "https://lab.example.edu/kiosk/remote.json",  // optional
  "config_token": "<random string>",             // optional; sent as "Authorization: Bearer <token>"
  "allow_adb": false,
  "allow_accounts": false,                       // true is necessary only for the Play Store path
  "user_wifi": false,                            // true shows the Wi-Fi screen to a person who does not have the PIN (§6.10a)

  // Keys that the remote config can replace.
  "neon_apk": {                                  // optional; omit to use the Play Store
    "version_code": 494,                     // install if Neon is absent or older than this
    "files": [                                   // one entry for a single APK, more for split APKs
      {"url": "https://lab.example.edu/kiosk/neon-2.9.47-prod.apk", "sha256": "<hex>"}
    ]
  },
  "dpc_apk": {                                   // optional; DPC self-update, same shape as neon_apk
    "version_code": 42,
    "files": [{"url": "https://github.com/<org>/<repo>/releases/download/v1.2.0/neon-kiosk.apk", "sha256": "<hex>"}]
  },
  "wifi": [
    {"ssid": "LabNet", "security": "psk", "password": "..."},
    {"ssid": "eduroam", "security": "eap", "eap": "peap", "phase2": "mschapv2",
     "identity": "...", "anonymous_identity": "anonymous@example.edu",
     "password": "...", "domain": "radius.example.edu", "ca_pem": "-----BEGIN CERTIFICATE-----..."},
    {"ssid": "KitRouter-01", "security": "psk", "password": "..."}
  ],
  "updates": {
    "mode": "postpone",                          // "postpone" | "none"
    "freeze": [{"start": "01-15", "end": "04-10"}]    // MM-DD; each at most 90 days, at least 60 days apart
  },
  "supported_sdk_max": 37,                       // kiosk screen shows a warning above this API level
  "hide_packages": [],                           // packages to hide with setApplicationHidden
  "lock_task_extra_packages": [],                // more packages for the lock task allowlist
  "bounce_delay_s": 3,
  "relock_after_s": 600,
  "screen_off_timeout_s": 600
}
```

**Merge rules**
- Effective config = QR config, with each remote-replaceable top-level key replaced by the remote value when the remote config contains that key.
- The merge always starts from the stored QR config. Thus, when a key is removed from the remote file, the QR value comes back.
- There is no deep merge. Objects and arrays (`wifi`, `updates`, `neon_apk`) are replaced as a unit.
- The DPC ignores and logs QR-only keys and unknown keys in the remote config.
- A remote config with an unsupported `schema`, invalid JSON or a failed fetch is rejected. The phone keeps the last good remote config.
- A QR config with an unsupported `schema` makes the kiosk screen show "Config schema N is not supported". The DPC then applies the defaults.
- Missing keys use the defaults shown above.

**Remote config fetch**
- HTTPS only. The DPC does not follow a redirect to a URL that is not HTTPS.
- The DPC fetches in the maintenance window (§2) if this boot has no successful fetch, and when the operator taps "Refresh config" in admin mode. Each automatic fetch holds the bounce until it ends.
- To apply a remote change on a phone, the operator reboots the phone or taps "Refresh config".
- The remote config is the path to change the Neon pin, the DPC version, the Wi-Fi networks and the update policy without a new QR code. It is also the place for large items such as `ca_pem`.

**Security model**
- The trust anchors are the printed QR code and the server behind `config_url`.
- Keep the QR code in the lab binder. Any person who holds the paper can read the Wi-Fi passwords, `config_token` and `pin_hash`.
- The PIN stops casual access by participants. It does not stop a person who has the QR code: a numeric PIN hash can be found by an offline search. The PIN lockout in §6.10 has the same limit.
- Protect `config_url` with `config_token`, or serve it only on the lab network. An open URL publishes the Wi-Fi credentials.
- A compromised config server can change Wi-Fi, the update policy and the APK pins. It cannot change the PIN, enable adb, change `config_url`, or install a Neon APK that is not signed with the `neon_cert_sha256` certificate. The platform rejects a DPC update that is not signed with the DPC key.
- Do not put a personal eduroam credential in either config. Use a device credential or a guest credential.
- Secrets in the lab password manager: the signing keystore and its passwords, the admin PIN, `config_token`, and the Wi-Fi credentials.

## 5. Provisioning QR format

Generated by `tools/kioskqr.py`:

```json
{
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": "<applicationId>/org.neonkiosk.AdminReceiver",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": "<stable URL of the latest released DPC APK>",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": "<base64url, no padding, SHA-256 of signing cert>",
  "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": true,
  "android.app.extra.PROVISIONING_WIFI_SSID": "<optional>",
  "android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE": "WPA",
  "android.app.extra.PROVISIONING_WIFI_PASSWORD": "<optional>",
  "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE": { "config": "<config JSON as string>" }
}
```

- The checksum is of the **signing certificate**, not the APK. It stays the same for all DPC releases. The printed QR code continues to work while the download URL serves the latest release.
- The three Wi-Fi extras are optional. The tool writes all three or none. Without them, the setup wizard asks the operator to select a network before the scan.
- `LEAVE_ALL_SYSTEM_APPS_ENABLED: true` keeps Settings and the Play Store available.

## 6. Components

### 6.1 `AdminReceiver : DeviceAdminReceiver`
- An empty subclass. With `minSdk 33`, provisioning goes through `PolicyComplianceActivity` only. Do not implement `onProfileProvisioningComplete`, and remove the `PROFILE_PROVISIONING_COMPLETE` action from the manifest.
- `companion fun component(ctx) = ComponentName(ctx, AdminReceiver::class.java)`.

### 6.2 `ProvisioningModeActivity` (action `GET_PROVISIONING_MODE`)
- Return `RESULT_OK` with `EXTRA_PROVISIONING_MODE = PROVISIONING_MODE_FULLY_MANAGED_DEVICE`. Pass the incoming admin-extras bundle through unchanged. Finish immediately with no UI.

### 6.3 `PolicyComplianceActivity` (action `ADMIN_POLICY_COMPLIANCE`)
- Save the QR config from the extras (if present), call `Policy.applyAll()` on the main thread, `setResult(RESULT_OK)`, finish.
- Leave the network work (APK install, remote config fetch) to HomeActivity. The system can stop a provisioning activity during a download.

### 6.4 `KioskConfig`
- A data class that mirrors §4, plus `load(ctx)`, `saveQr(ctx, bundle)`, `saveRemote(ctx, json)` and `merge(qr, remote)`.
- `merge` implements the merge rules in §4, including the QR-only filter.
- Parse with `org.json` (platform). Unit tests cover the merge rules and the defaults.
- A local PIN override (set from admin mode) is in a separate pref, `pin_hash_local`. It has precedence over `pin_hash`.

### 6.5 `Policy.applyAll(ctx)`

Each step is wrapped, so that one failure does not stop the other steps. Each step writes a log line.

1. Return early (and log) if `!dpm.isDeviceOwnerApp(packageName)`.
2. `addPersistentPreferredActivity(admin, HOME filter [MAIN + HOME + DEFAULT], HomeTrampolineActivity)` (§6.9a). The step reads the current HOME first. That read needs a `<queries>` entry for the intent MAIN + HOME: without it, package visibility hides the stock launcher, the DPC looks like the only HOME, and the step never writes.
3. `setLockTaskPackages(admin, [ownPackage, neonPackage] + lock_task_extra_packages)`. Set it always, also while admin mode is active. Admin mode does not change the allowlist (see §6.8).
4. `setLockTaskFeatures(admin, LOCK_TASK_FEATURE_HOME or LOCK_TASK_FEATURE_GLOBAL_ACTIONS)`. HOME sends the Home button to HomeActivity. GLOBAL_ACTIONS keeps the power menu, so that the operator can shut down the phone. No NOTIFICATIONS feature, thus no shade and no quick settings.
5. `setKeyguardDisabled(admin, true)` and `setStatusBarDisabled(admin, !KioskState.isPaused)`.
6. `setGlobalSetting(admin, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, "0")`. Neon uses the USB-C port, so the phone is not on external power during use. The setting would only keep the screen on while the phone charges on the bench.
7. `setSystemSetting(admin, Settings.System.SCREEN_OFF_TIMEOUT, ms)`.
8. User restrictions:
   - Add `DISALLOW_SAFE_BOOT` and `DISALLOW_ADD_USER`.
   - Add or clear `DISALLOW_DEBUGGING_FEATURES` from `allow_adb`.
   - Add or clear `DISALLOW_MODIFY_ACCOUNTS` from `allow_accounts`.
   - **Do not** set `DISALLOW_FACTORY_RESET` (recovery reset plus QR is the recovery path for a lost PIN), `DISALLOW_CONFIG_WIFI`, or `DISALLOW_USB_FILE_TRANSFER` (researchers copy recordings through USB).
9. `setFactoryResetProtectionPolicy(admin, FactoryResetProtectionPolicy.Builder().setFactoryResetProtectionEnabled(false).build())`. Catch `UnsupportedOperationException` and log it. This keeps the recovery path free of FRP when a Google account is on the phone.
10. `setSystemUpdatePolicy` from `updates`:
    - `postpone`: `createPostponeInstallPolicy()`, then `setFreezePeriods(...)` built from `freeze`. Catch `ValidationFailedException` and log it.
    - `none`: `setSystemUpdatePolicy(admin, null)`. Use it when the operator wants to install a supported update from admin mode.

    Platform limits, which the documentation must state:
    - A postpone policy holds each update for one period of 30 days at most. Then the system asks the user to install it.
    - The platform documentation says that security updates are not affected by the policy.
    - A freeze period is 90 days at most, and two freeze periods must be at least 60 days apart.

    There are no `windowed` or `automatic` modes. They install updates automatically, which is contrary to the goal.
11. `hide_packages`: `setApplicationHidden(admin, pkg, true)` for each entry. Keep the applied list in prefs and unhide the entries that are no longer in the config. Skip the DPC package and `neon_package`. This is the mechanism for the Samsung update-client experiment in §11 item 5.
12. If Neon is installed: grant each dangerous permission that it requests (`PackageManager.getPackageInfo(GET_PERMISSIONS)`, keep only those with `PermissionInfo.protection == PROTECTION_DANGEROUS`) with `setPermissionGrantState(..., GRANTED)`. Log failures, do not throw. Log `dpm.canAdminGrantSensorsPermissions()` one time.
13. `WifiProvisioner.applyIfChanged(ctx, config.wifi)`.

### 6.6 `WifiProvisioner`
- `applyIfChanged` does the work only when one of these conditions is true:
  - the SHA-256 of the canonical `wifi` JSON is different from the pref `wifi_applied_sha256`;
  - an SSID from the config is missing from `WifiManager.getCallerConfiguredNetworks()`;
  - the caller sets `force` ("Refresh config" in admin mode).

  Reason: an update of the connected network can cause a reconnect, and `applyAll` runs on each Home press.
- For each entry, build a `WifiConfiguration`: quoted SSID, `setSecurityParams(SECURITY_TYPE_OPEN | _PSK | _EAP)`. The PSK goes in `preSharedKey = "\"pw\""`.
- EAP: `WifiEnterpriseConfig` with `eapMethod` (PEAP/TTLS), `phase2Method` (MSCHAPV2/PAP), identity, anonymous identity, password, `domainSuffixMatch`, and `caCertificate` parsed from PEM with `CertificateFactory`.
- Upsert: find the network by SSID in `getCallerConfiguredNetworks()`. Set its `networkId` if found. Call `addNetworkPrivileged(config)` and log the `AddNetworkResult` status code. Then `enableNetwork(id, false)`.
- Remove the networks in `getCallerConfiguredNetworks()` that are no longer in the config. That list contains only networks that the DPC created, so networks that the operator added by hand in admin mode are never removed.
- These calls need only `ACCESS_WIFI_STATE` and `CHANGE_WIFI_STATE` for a device owner. Remove `ACCESS_FINE_LOCATION` from the manifest.

### 6.7 `ApkInstaller` (+ `InstallResultReceiver`)
- One installer for two packages: Neon Companion (`neon_apk`) and the DPC itself (`dpc_apk`).
- `ensure(ctx, packageName, spec, expectedCertSha256, allowUpgrade, force, onStatus)` runs on a background `Thread`. With `allowUpgrade = false` (the default), it does nothing when the package is installed. Only the maintenance window (§2) and "Refresh config" pass `true`. `force` ignores the wait after a failed attempt. A process-wide guard permits one run at a time for each package. More calls while a run is active return immediately. `onResume` calls it on each Home press.
  - If `spec` is absent, do nothing.
  - If the package is installed with `versionCode >= spec.version_code`, do nothing.
  - Download each entry in `files` to `cacheDir` with `HttpURLConnection` (HTTPS only). Check each SHA-256. Stop on a mismatch.
  - For Neon: stop if `neon_cert_sha256` is not set in the QR config. Read the signing certificate of the downloaded base APK with `getPackageArchiveInfo(path, GET_SIGNING_CERTIFICATES)` and stop if its SHA-256 is different.
  - Open a `PackageInstaller` session: `MODE_FULL_INSTALL`, `setAppPackageName`. Write all files into the session, then commit with `PendingIntent.getBroadcast(InstallResultReceiver, FLAG_MUTABLE | FLAG_UPDATE_CURRENT)`.
- `InstallResultReceiver`: log `EXTRA_STATUS` and `EXTRA_STATUS_MESSAGE`, store the last result for each package in prefs for admin mode, and run `Policy.applyAll()` so that the permissions of Neon are granted.
- **Never downgrade.** A downgrade needs an uninstall, which can delete recordings. If the installed version is newer than the pin, log it and do nothing.
- **DPC self-update.** The install stops the DPC process. Device owner status stays. `BootReceiver` also listens for `MY_PACKAGE_REPLACED` and calls `Policy.applyAll()`, then starts HomeActivity.
- Debug builds permit cleartext HTTP, so that M2 can use a local server.

### 6.8 `KioskState` (+ `RelockReceiver`)

Facts from the platform source (`LockTaskController`) that set this design:
- When a package leaves the lock task allowlist, the system terminates the locked tasks of that package. An empty allowlist would thus terminate the DPC task that runs AdminActivity.
- When the root locked task calls `Activity.stopLockTask()`, the system finishes all other locked tasks and leaves the root task alone.
- The DPC task is always the root locked task, because each lock task session starts with `HomeActivity.startLockTask()` before Neon starts. This is true only if there is one DPC task (§6.9a).
- A task joins lock task mode only when an activity starts in it. A Neon task that was started unlocked stays out of the next lock task session until it gets a new start (§6.9 step 6).

Thus admin mode uses `stopLockTask()` and does not change the allowlist. In both cases the system clears the Neon task. The admin menu must tell the operator to stop a recording first (§6.10), and §11 item 8 checks what happens to a recording.

- Prefs: `pause_boot_count` and `pause_deadline_elapsed_ms` (`Long.MAX_VALUE` means until reboot).
- `isPaused(ctx)` = `pause_boot_count == BOOT_COUNT && elapsedRealtime() < pause_deadline_elapsed_ms`. A reboot always ends admin mode, and no boot receiver is necessary for that. The state expires at the deadline also when the alarm is late or blocked.
- `pause(activity, durationMs)`:
  - `activity.stopLockTask()`. The activity must be in the HomeActivity task.
  - write the two prefs;
  - `setStatusBarDisabled(admin, false)`;
  - schedule `AlarmManager.setAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP, deadline, RelockReceiver)`. Skip the alarm for "until reboot".
- `extend(ctx, durationMs)`: move the deadline and the alarm.
- `kioskIntent(ctx)`: the one explicit intent for HomeActivity with `NEW_TASK`. Each start of the kiosk screen from app code uses it.
- `relock(ctx)`: clear the prefs, cancel the alarm, `Policy.applyAll()`, start `kioskIntent` with `CLEAR_TASK`.
- `RelockReceiver.onReceive` calls `relock()`. The activity start from the background is an unknown (§11 item 2).

### 6.9 `HomeActivity` (LAUNCHER, `singleTask`)
- The UI is built in code: a full-screen dark view with a status line and a small footer. The footer shows the DPC version, the IP address and a "long-press for admin" hint. The root view applies the system bar insets as padding, because `targetSdk 35` enforces edge-to-edge.
- Warnings on the kiosk screen:
  - "Android N is not in the supported list" when `Build.VERSION.SDK_INT > supported_sdk_max`.
  - "System update pending since <date>" when `dpm.getPendingSystemUpdate(admin)` is not null.
- `onResume`:
  1. If the app is not device owner, show "Not provisioned (not device owner)" and stop.
  2. `Policy.applyAll()`.
  3. If the maintenance window is open (the pref `neon_launched_boot_count` is different from `BOOT_COUNT`), `config_url` is set, and the pref `config_fetch_boot_count` is different from `BOOT_COUNT`: fetch on a thread, save, and apply again. Show "Checking config..." and hold the bounce until the fetch ends. The work after the fetch runs from application context, so that it does not depend on this activity instance.
  4. `ApkInstaller.ensure(...)` for the DPC, then for Neon, with `allowUpgrade` equal to "the window is open". Show "Installing ..." and hold the bounce while a run is active.
  5. If paused, show "Admin mode, locks again in mm:ss" with three buttons: **Extend** (adds `relock_after_s`), **Lock now**, **Admin menu** (asks for the PIN again). No bounce.
  6. Otherwise `startLockTask()`, show "Returning to Neon Companion... N", and after `bounce_delay_s` launch `pm.getLaunchIntentForPackage(neon)` with `FLAG_ACTIVITY_NEW_TASK` and `ActivityOptions.makeBasic().setLockTaskEnabled(true).toBundle()`. The first launch after each `startLockTask()` that started a new session (the state was `LOCK_TASK_MODE_NONE`) adds `FLAG_ACTIVITY_CLEAR_TASK`, so that a Neon task from "Open Neon Companion unlocked" joins the session. Later bounces do not add it, so a Home press does not restart Neon. The first launch in a boot writes `neon_launched_boot_count`, which closes the maintenance window.
  7. If Neon is not installed, show "Neon Companion not installed" (and the last install error, if there is one).
- Touch-down anywhere stops the countdown. A long-press (2 s) starts `AdminActivity`. Touch-up before 2 s starts the countdown again.
- `onPause` cancels a pending bounce.
- Back does nothing.

### 6.9a `HomeTrampolineActivity` (HOME, `Theme.NoDisplay`, own `taskAffinity`)
Found on the emulator in M1. Only the system can start an activity as the home type. If HomeActivity has the HOME filter, the Home button makes a home-type task and each app start (relock, package replace) makes a second, standard task. Then `stopLockTask()` can come from a task that is not the root locked task, and it does not end lock task mode.
- The trampoline has the HOME filter and is the persistent preferred HOME. Its `onCreate` starts `KioskState.kioskIntent()` and calls `finish()`.
- HomeActivity has no HOME filter. There is thus one kiosk task, always of the standard type, and it is the root locked task.
- The trampoline needs its own `taskAffinity`. Without it, HomeActivity starts inside the home-type task after a boot.
- The trampoline has `excludeFromRecents`.

### 6.10 `AdminActivity`
- The activity must stay in the HomeActivity task: no `taskAffinity`, no `NEW_TASK`. `stopLockTask()` works only from the root locked task.
- **The PIN pad comes first.** Use an `EditText` with `inputType=numberPassword`, plus an OK button.
  - Verify with `Pin.verify()` on a background thread.
  - Rate limit: after 5 failures, lock out for 30 s × 2^(n−5), with a maximum of 1 h. Store the failure count, `lockout_boot_count` and `lockout_until_elapsed_ms` in prefs. If the boot count changed while a lockout was active, start the full lockout again. Thus a reboot does not clear a lockout.
  - Show "Locked for N s" during a lockout.
  - A return to the activity (`onResume` after `onStop`) always asks for the PIN again.
- **Menu** (shown after the PIN). The menu shows this text at the top: "An action that leaves the kiosk closes Neon Companion. Stop the recording first." Each such action calls `KioskState.pause(this, relock_after_s)` first, then starts its target with `FLAG_ACTIVITY_NEW_TASK`.
  - **Wi-Fi**: `Settings.Panel.ACTION_WIFI`, with `Settings.ACTION_WIFI_SETTINGS` as the fallback.
  - **Open Neon Companion unlocked**, for sign-in and debugging.
  - **Neon app info**: `ACTION_APPLICATION_DETAILS_SETTINGS` for `package:<neon>`. Use it for the Samsung "Never sleeping apps" and battery settings.
  - **Full Settings**.
  - **Refresh config** (does not leave the kiosk): fetch `config_url`, merge, `applyAll` with a forced Wi-Fi apply, open the maintenance window again, then `ApkInstaller.ensure` for both packages with `allowUpgrade` and `force`. The open window lets a DPC self-update continue with the Neon install after the process restart.
  - An admin action resolves its target before it pauses. If no activity handles the intent, the menu shows a message and the kiosk stays locked.
  - **Exit kiosk until reboot**: `pause(this, Long.MAX_VALUE)`.
  - **Change PIN** (does not leave the kiosk): enter it two times, write `pin_hash_local`.
  - **Status (read-only)**: DPC version, Android version and security patch level, pending system update, Neon version, last install result for each package, config source and fetch time, IP addresses, update policy.
  - **Lock now**.
- The lock-again deadline is in `KioskState` only. AdminActivity has no deadline of its own. After 60 s with no interaction on the PIN pad or the menu, the activity calls `finish()`.

### 6.10a `WifiActivity` (only with `user_wifi: true`)
- Purpose: a person in the field, who does not have the PIN, can put the phone on a different Wi-Fi network. `user_wifi` is a QR-only key and is `false` by default.
- HomeActivity shows a **Wi-Fi** button while the kiosk is locked. The button starts WifiActivity in the kiosk task (no `taskAffinity`, no `NEW_TASK`), so lock task mode stays on and Neon stays open.
- The system Wi-Fi panel is not usable for this: it is part of Settings, and the lock task allowlist is for whole packages.
- Scan results and the name of the connected network need the location permission and location on. With `user_wifi: true`, `Policy.applyAll` gives the kiosk app the two location permissions and turns location on. With `user_wifi: false` this step does not run and takes nothing back.
- The screen adds open, WPA2-Personal and WPA3-Personal networks through `WifiProvisioner.save` (`addNetworkPrivileged`), then calls `enableNetwork(id, true)`. No connection in 25 s, or a stop of the activity before the result, counts as a failure, and a network that the attempt added is removed.
- A network that connected is recorded in prefs (`wifi_user_networks`). `WifiProvisioner` does not remove a recorded network when the `wifi` list changes. A config entry with the same SSID takes the network over and drops the record.
- A saved network (config, this screen or operator) is joined as it is. The screen never writes over it. **Forget** shows only for a network from this screen.
- If Wi-Fi is off, the screen shows **Turn Wi-Fi on** (`setWifiEnabled`, which a device owner can call).
- Not possible: enterprise networks, hidden networks and networks with a sign-in page. `startCaptivePortalApp` is for the system only, and the portal app is a different package. The screen shows a message for a network that has the captive portal capability.
- The activity finishes after 120 s with no input.

### 6.11 `Pin`
- Format: `pbkdf2-sha256$<iter>$<salt b64>$<hash b64>`, with a 16-byte salt and a 32-byte hash. Use `SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")`.
- The comparison must be constant-time (`MessageDigest.isEqual`).
- It must accept hashes from `tools/kioskqr.py` (Python `hashlib.pbkdf2_hmac`). Add a unit test with a fixed vector from the Python tool.

### 6.12 `BootReceiver`
- Actions: `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`.
- `BOOT_COMPLETED`: call `Policy.applyAll()`. The kiosk screen starts by itself through the persistent HOME (the trampoline), and it can start before this broadcast arrives. The pause state does not depend on this receiver (§6.8).
- `MY_PACKAGE_REPLACED`: call `Policy.applyAll()`, then start `KioskState.kioskIntent()`.

### 6.13 `DebugConfigReceiver` (debug source set only)
- `adb shell am broadcast -a org.neonkiosk.DEBUG_SET_CONFIG -n <appId>/org.neonkiosk.DebugConfigReceiver --es config '<json>'`
- It saves the JSON as the QR config, then calls `applyAll`. It is protected by `android.permission.DUMP`, which only the adb shell holds.
- A second action, `org.neonkiosk.DEBUG_RELEASE_OWNER`, gives up device owner for M4, so that a test phone does not need a factory reset. It first undoes what the system does not remove with the owner: hidden packages, the disabled keyguard, the disabled status bar and the persistent HOME. Then it erases the prefs, calls `clearDeviceOwnerApp` and removes the active admin. Checked on the emulator: no owner, the launcher is back, and `adb uninstall` succeeds.

## 7. `tools/kioskqr.py`

Python 3.10+. The only dependency is `segno` (pure Python, PNG output without Pillow).

```
kioskqr.py hash-pin                         # prompts two times, prints pin_hash
kioskqr.py checksum --apk dpc.apk           # runs apksigner, prints base64url cert SHA-256
kioskqr.py checksum --apk neon.apk --hex    # hex form, for neon_cert_sha256
kioskqr.py checksum --cert-sha256 AB:CD:... # or from a hex digest
kioskqr.py build --config config/lab.json --dpc-url URL --checksum CK
                 [--app-id org.neonkiosk] [--wifi-ssid S --wifi-password P]
                 [--max-bytes 1500] [--out qr.png] [--json-out qr.json]
kioskqr.py check-remote --config config/remote.json
```

- `build` validates the config against §4:
  - known keys, MM-DD freeze dates, each freeze at most 90 days, freezes at least 60 days apart, PIN hash format;
  - `neon_apk` needs `neon_cert_sha256`;
  - a config with no `neon_apk` needs `allow_accounts: true`, because the Play Store needs a Google account.
- `build` removes keys that are equal to the defaults, minifies the config JSON and embeds it as a string.
- `build` writes the three Wi-Fi extras only when `--wifi-ssid` is given.
- `build` fails when the payload is larger than `--max-bytes`, with a message that points to `config_url`. The absolute limit is 2,953 bytes (version 40, level L), but a QR code that dense is hard to scan from paper. The default of 1,500 is a first value. M4 measures the real limit (§11 item 6).
- `build` uses error-correction level M if the payload fits in the same QR version, else L. It prints the payload size and the QR version.
- `check-remote` validates a remote config: remote-replaceable keys only, and the same value checks.
- Checksum: `apksigner verify --print-certs`, take the "SHA-256 digest" line, convert hex to bytes, then `base64.urlsafe_b64encode(...).rstrip(b"=")`.

## 8. CI (`.github/workflows/build.yml`)

- **Triggers:** push to `main`, tags `v*`, manual dispatch.
- **All triggers:**
  1. `actions/checkout`, `actions/setup-java` (17, temurin), `gradle/actions/setup-gradle`. The build uses the committed wrapper.
  2. `./gradlew :app:assembleDebug :app:testDebugUnitTest`.
- **Tags `v*` only (release):**
  1. Decode the `KIOSK_KEYSTORE_B64` secret to a temp file. Export `KIOSK_KEYSTORE`, `KIOSK_KEYSTORE_PASSWORD`, `KIOSK_KEY_ALIAS` and `KIOSK_KEY_PASSWORD`.
  2. `./gradlew :app:assembleRelease -PversionCode=${{ github.run_number }} -PversionName=${GITHUB_REF_NAME}`.
  3. Copy `app/build/outputs/apk/release/app-release.apk` to `neon-kiosk.apk`.
  4. Compute the cert checksum with `apksigner` from `$ANDROID_HOME/build-tools` and write it to `signature-checksum.txt`.
  5. Write `dpc_apk.json`: the `dpc_apk` config fragment with the URL of the versioned asset, its SHA-256 and the version code. The operator copies it into the remote config.
  6. Create the versioned release with the three files.
  7. Update the rolling release `dpc-latest`: `gh release view dpc-latest || gh release create dpc-latest ...`, then `gh release upload dpc-latest --clobber`.
- `dpc-latest` moves only on a tag. A push to `main` never changes what the printed QR code installs.
- **Stable DPC URL:** `https://github.com/<org>/<repo>/releases/download/dpc-latest/neon-kiosk.apk`. The phone downloads it without authentication. The release must be public, or a lab web server must mirror it.
- The keystore is never committed. `config/*.json` (except the examples) is ignored by git.

## 9. Documentation (operator-facing; write this last)

Two files, written in ASD-STE100. The usual operator task is "scan the QR code", so a full Diataxis tree is too much structure. The README keeps the Diataxis separation as its section sequence: tasks first, design notes last. Lookup material is in one reference file.

**`README.md`**, sections in sequence of how frequently an operator needs them:
1. **What this is**, in one paragraph.
2. **Provision a phone:**
   1. Do a factory reset.
   2. Tap the welcome screen 6 times.
   3. Connect to Wi-Fi if the phone asks.
   4. Scan the QR code.
   5. Wait for the kiosk screen.
   6. Open admin mode, then "Open Neon Companion unlocked". Sign in to Pupil Cloud with **email and password**, not with Google.
   7. Connect Neon one time and accept the USB permission prompt with "always".
   8. Admin, then "Neon app info": set battery to unrestricted and add Neon to "Never sleeping apps".
   9. Lock.
3. **Daily use:** Home returns to Neon. A 2-second long-press on the kiosk screen opens admin mode.
4. **Change the config:** edit the remote config, run `kioskqr.py check-remote`, upload, then admin, "Refresh config". Or build a new QR code and provision again.
5. **Update Neon Companion:** get the APK, compute the hashes, change `neon_apk`. Pupil Labs recommends regular app updates. With a pinned APK, the lab must do them.
6. **Update the DPC:** tag a release, copy `dpc_apk.json` into the remote config, then admin, "Refresh config". Phones with no `config_url` need `adb install -r` (with `allow_adb`) or a new provisioning.
7. **Install an OS update:** check the Pupil Labs compatible-devices page, set `updates.mode` to `none`, install from Settings, set `postpone` again. State the platform limits from §6.5 step 10 here, and what the kiosk screen warnings mean.
8. **Recover a phone:** lost PIN or broken state. Reset from recovery mode (power + volume up with USB connected), then provision again.
9. **Secrets and where they are:** the list from §4.
10. **Create the keystore (one time only):** `keytool -genkeypair -v -keystore neon-kiosk.jks -alias neonkiosk -keyalg RSA -keysize 4096 -validity 36500`.
11. **Design notes:** why device owner and lock task mode, why there is no MDM server, why an action that leaves the kiosk closes Neon, and the security model from §4.

**`docs/reference.md`**
- Config keys: defaults, QR-only or remote-replaceable, merge rules.
- The provisioning QR payload.
- The `kioskqr.py` commands.
- The admin menu: each action and whether it leaves the kiosk.
- The policies that the DPC applies.

## 10. Milestones and acceptance checks

**M0: builds.**
- Unpack the scaffold zip to the repo root (done; the zip is removed).
- Update AGP, Kotlin and Gradle to the current stable versions. Commit the Gradle wrapper. Replace the deprecated `kotlinOptions` block with `kotlin { compilerOptions { ... } }`.
- Add the test-only dependencies from §2.
- Manifest changes:
  - Add a `<queries>` entry for the intent MAIN + LAUNCHER. `neon_package` is configurable, and package visibility hides other packages from `getPackageInfo` and `getLaunchIntentForPackage`.
  - Add `<queries>` entries for the intent MAIN + HOME (§6.5 step 2) and for the Settings intents that the admin menu starts (§6.10).
  - Remove `ACCESS_FINE_LOCATION`.
  - Remove the `PROFILE_PROVISIONING_COMPLETE` action from `AdminReceiver`.
  - Add `MY_PACKAGE_REPLACED` to `BootReceiver`.
  - Debug manifest: `android:usesCleartextTraffic="true"`.
- Check: `./gradlew :app:assembleDebug :app:testDebugUnitTest` succeeds.

**M1: emulator, device owner through adb.**
- Use emulators with no accounts, at API 35 and at the API level of the lab phones. Run `adb install`, then `adb shell dpm set-device-owner <appId>/org.neonkiosk.AdminReceiver`.
- Push a test config through DebugConfigReceiver. Set `neon_package` to a small test APK as a stand-in for Neon.
- Checks:
  - Home bounces to the stand-in app.
  - Recents and the notification shade are blocked.
  - The power menu works.
  - Long-press, PIN, menu works.
  - An action that leaves the kiosk keeps the DPC task alive and clears the stand-in task.
  - The Wi-Fi panel opens while admin mode is active.
  - The phone locks again after the deadline, after "Lock now", and "Extend" moves the deadline.
  - After "Open Neon Companion unlocked" and a lock, the existing stand-in task is in lock task mode (Recents is blocked).
  - A reboot during "Exit until reboot" gives a locked kiosk, with no time window in which the kiosk is open.
  - A wrong PIN 5 times starts the lockout. A reboot does not clear the lockout.
  - A Home press with an unchanged config makes no Wi-Fi calls other than `getCallerConfiguredNetworks()` (check the log).
  - A removed Wi-Fi entry is removed from the phone. A network added by hand stays.
- Results (API 35 `google_apis` emulator, the Clock app as the stand-in): all checks pass after the fixes in §6.5 step 2, §6.9 step 6 and §6.9a, with these exceptions:
  - The power menu check has no result. `adb shell input keyevent --longpress KEYCODE_POWER` shows nothing on the emulator, locked or not. It moves to §11 item 14.
  - Recents is blocked while the kiosk is locked from boot. After Recents was used one time in admin mode, the key event `KEYCODE_APP_SWITCH` opens the launcher overview also while the kiosk is locked. The overview shows only the locked tasks. See §11 item 15.
  - The FRP step logs "not supported", because the emulator has no persistent data block.
  - The lock from the background by the alarm works on the emulator (the log shows `BAL_ALLOW_ALLOWLISTED_COMPONENT`). The alarm is inexact: a 30 s deadline fired after 40 to 50 s. §11 item 2 stays open for One UI.
  - One Home press makes one `applyAll` call, and the resume of HomeActivity takes approximately 80 ms.

**M2: pinned APK install.** Serve APKs and a remote config from a local server.
- Checks:
  - A single APK installs with no prompt.
  - A split APK set installs with no prompt.
  - A wrong SHA-256 is rejected and shown in Status.
  - An APK with a different signing certificate is rejected and shown in Status. This also confirms that `getPackageArchiveInfo` returns the signing info.
  - A lower `version_code` pin does not downgrade.
  - Two fast Home presses start one download only.
  - After the first start of the stand-in app in a boot, a new pin in the remote config causes no fetch and no install at a Home press. A reboot or "Refresh config" installs it.
  - With no network at boot, the kiosk screen holds for the network wait one time only. A stopped DPC process (`adb shell am kill`) does not cause a second hold.
  - With the stand-in app absent, a Home press outside the window still installs it.
  - DPC self-update: the new version installs, the app is still device owner, and the kiosk is locked afterward.
  - QR-only keys in the remote config are ignored. A removed remote key falls back to the QR value.
- Results (API 35 emulator, a stand-in package built with `aapt2` and `apksigner`, a local server that logs the `Authorization` header): all checks pass, with no source change. Notes:
  - The remote config and the same-origin APK downloads carry the token. A config with no `config_url` sends no token.
  - Boot with a pending pin: kiosk resume, fetch, install, then the first stand-in start approximately 7 s after the resume.
  - Boot with no network: one hold of approximately 23 s (20 s network wait and the bounce delay). After `am kill`, a Home press bounces in 3 s.
  - DPC self-update from "Refresh config": the system stops the process, `MY_PACKAGE_REPLACED` brings the kiosk back, and the stand-in is in the foreground and locked approximately 6.5 s after the stop. The stock launcher did not start in between.
  - `adb uninstall` of a package in a locked task fails with `DELETE_FAILED_APP_PINNED`. To remove Neon Companion, leave the kiosk first.
  - A config push through DebugConfigReceiver opens the maintenance window, as provisioning does. The closed-window checks must not follow a push directly.

**M3: QR provisioning on the emulator.** The emulator needs a camera feed: use the virtual scene, or `adb emu` to inject the image. If that is not practical, go to M4.
- Check: the phone provisions from the QR code, and the config arrives through the admin extras.
- Result: not run. The `google_apis` API 35 image has no setup wizard package, so there is no welcome screen to start QR provisioning from. `ProvisioningModeActivity`, `PolicyComplianceActivity` and the read of the admin extras have thus no run-time check before M4 (§11 item 6).

**M4: real S25 with real Neon.** Work through each item in §11.

**M5: handover.**
- CI is green, and a tag publishes `dpc-latest`.
- The QR code is printed with the 9 provisioning steps on the same sheet. The config and secrets are in the password manager.
- Dry run: a person other than the author provisions a phone with only the documentation.

## 11. Must verify on real hardware (unknowns)

1. **USB permission prompt in lock task mode.** Does the "Allow Neon Companion to access Neon?" system dialog show and work while the phone is locked? Lock task mode blocks activities from packages that are not on the allowlist, and the dialog is a SystemUI activity. Candidates, in this sequence:
   - Grant "always" one time in admin mode during setup. Check that it stays after a reboot and with a second Neon module.
   - Add `com.android.systemui` to `lock_task_extra_packages`. This is not verified.
2. **Lock again from the background.** Does `RelockReceiver` then `startActivity` work while Settings is in the foreground? Current Android documentation does not list a device-owner exemption from the background-activity-start limits. If the start is blocked, the pause state still expires at the deadline, and the phone locks at the next Home press. A full-screen-intent notification is a possible addition.
3. **Sensor permission grants.** Does `setPermissionGrantState` succeed for all permissions that Neon requests on a fully managed device with One UI 8? Record the log, including `canAdminGrantSensorsPermissions()`.
4. **Samsung battery behavior.** On battery, with the screen off and Neon in "Never sleeping apps", does Neon continue to record and to stream through the real-time API?
5. **Update deferral.** Does the postpone policy hold Samsung FOTA on the S25 for 30 days? Does a freeze period hold it? Check Settings, "Software update" and the kiosk screen warning. Then test `hide_packages` with the Samsung update-client packages as an experiment. Other options: block WAN on the travel router of the kit, or Knox E-FOTA.
6. **QR provisioning on Samsung.** Does the 6-tap trigger work on the S25 welcome screen? Samsung can show a Knox notice during setup. Measure the largest payload that scans reliably from paper, and set the `--max-bytes` default from that.
7. **Wi-Fi panel in admin mode.** Confirm that `Settings.Panel.ACTION_WIFI` opens and saves networks after `stopLockTask()`.
8. **A recording when the operator leaves the kiosk.** `stopLockTask()` clears the Neon task. Start a recording, then use an admin action that leaves the kiosk. Does the recording continue, stop cleanly, or become corrupt? If the result is not acceptable, the alternative is to stay in lock task mode and add the target package (for example Settings) to the allowlist for the duration of admin mode.
9. **FRP is off.** With `allow_accounts: true`, add a Google account, do a recovery-mode reset, and confirm that the setup wizard does not ask for that account.
10. **`getCallerConfiguredNetworks()` and `addNetworkPrivileged()` on One UI.** Confirm that both work for a device owner with no location permission.

11. **Pupil Cloud sign-in with `DISALLOW_MODIFY_ACCOUNTS`.** Does the email sign-in in Neon Companion work with `allow_accounts: false`? An app that stores its sign-in through the Android account manager fails under this restriction. If it fails, the QR config needs `allow_accounts: true`, and FRP protection then depends on item 9.
12. **Neon Companion and lock task auto-entry.** If the Neon manifest declares `lockTaskMode="if_whitelisted"`, "Open Neon Companion unlocked" starts it locked, because Neon stays on the allowlist. Check that Recents works after that action.
13. **Kiosk after a DPC self-update.** The update removes the DPC task and ends lock task mode. Confirm that the kiosk screen comes back by itself and that the Samsung launcher is not reachable in between. If it is, add the launcher package to `hide_packages`.
14. **Power menu.** With the kiosk locked, hold the side key (or use the key combination that One UI assigns to the power menu). Confirm that the menu shows and that "Power off" and "Restart" work. The emulator gave no result.
15. **Recents after admin use.** Use Recents one time in admin mode, lock, then try the Recents gesture or button. On the emulator the launcher overview opened by key event and showed only the locked tasks. If One UI shows the overview, check that nothing outside the kiosk is reachable from it. The fix is the launcher package in `hide_packages`. On the emulator, a hidden launcher blocked the overview, also after a reboot, and the kiosk and the Home key continued to work. Two effects to check on the S25 before this goes into the default config: Recents is then also absent in admin mode, and with gesture navigation the launcher can be the component that handles the Home gesture (the emulator gave no result for the gesture).

### 11a. Results on the S25 (SM-S931B, Android 16, One UI 8.5), 2026-12-14

Setup: debug build, device owner through adb, Neon Companion 2.9.47-prod (version code 494) installed through adb, config pushed through DebugConfigReceiver with `allow_adb: true` and `allow_accounts: false`.

| Item | Result |
|---|---|
| 1 USB prompt | The system dialogs do not show while the kiosk is locked: the log has lock task violations for `UsbConfirmActivity`, `UsbPermissionActivity` and `UsbDebuggingActivity`. The two "always" grants made in admin mode hold in the locked kiosk, also after a replug and after a reboot (they are in the persistent USB preferences). No change to `lock_task_extra_packages` is necessary. |
| 2 Lock from the background | Works (`BAL_ALLOW_ALLOWLISTED_COMPONENT`). The inexact alarm fired 233 s after a 300 s deadline. Fixed: `setExactAndAllowWhileIdle` with the `USE_EXACT_ALARM` permission. After the fix, a 60 s pause locked at 60 s. |
| 3 Permission grants | All 7 runtime permissions granted and policy-fixed, `canAdminGrantSensorsPermissions=true`. The grant state of the two location permissions reads as "denied" while Neon is in the background. The DPC keeps a memo so that it does not write them at each Home press. |
| 7 Wi-Fi panel | Opens in admin mode. Saving a network there is not tested. |
| 8 Recording when the operator leaves the kiosk | With a Neon task that started outside the lock task session: the recording continued and was complete. With a Neon task that started inside the session (the state after a reboot): the system removes the Neon task, and the Neon process and its foreground services stay. The recording continued in that state too and was complete. The admin menu warning is thus too strong for Neon 2.9.47, but a later Neon version can behave differently, so it stays. |
| 11 Sign-in with accounts blocked | The Pupil Cloud sign-in works. The phone has 0 Android accounts afterward. |
| 12 Lock task auto-entry | The Neon manifest has no `lockTaskMode`. "Open Neon Companion unlocked" starts it unlocked. |
| 13 Kiosk after a DPC update | `adb install -r` of the DPC returns to a locked kiosk with Neon in the foreground. |
| 14 Power menu | Shows with the side key and volume down. |
| 15 Recents after admin use | Blocked on One UI, by key event and by touch. The Samsung launcher does not need to be hidden. |
| Reboot | Kiosk locked 5.5 s after the screen comes on, with no keyguard and no launcher in between. |

Item 6 (QR provisioning), 2026-12-14, as reported by the operator, with no adb check afterward: a factory reset, the 6-tap trigger, a scan of the QR code from a PC screen (payload of approximately 1150 bytes), the download of the release APK `v0.1.1` from the public `dpc-latest` address, the install of Neon Companion from the Google Drive pin, and the first setup of Neon in admin mode all worked. The kiosk screen showed "Neon Companion setup is not complete" before the first setup. The setup wizard showed a Knox notice ("your device is managed by your organization"), which did not stop the provisioning. This was the first run of `ProvisioningModeActivity`, `PolicyComplianceActivity` and the release build on a phone. A scan from paper and the largest reliable payload are not measured.

Open: items 4, 5, 9, 10 (Wi-Fi from the config; the pinned install on One UI is done), a save in the Wi-Fi panel (item 7), the remote config and a DPC self-update on the phone, and a QR code with `allow_adb: false`.

Build memory, measured on the development PC: a clean `:app:assembleRelease :app:testDebugUnitTest` with `-Xmx384m`, one worker, no daemon and the in-process Kotlin compiler took 113 s, with a peak of 1.5 GB working set across 3 JVMs (the lint check of the release build is one of them). A CI runner with 1 GB of RAM is thus not sufficient.

Findings that were not in the list:

- **Neon first start.** At its first start, Neon asks for the battery exemption (a Settings dialog), then for access to the Documents folder (the system file picker), then for the sign-in. Lock task mode blocks the first two, and Neon shows a black screen. All three work in "Open Neon Companion unlocked" and persist. HomeActivity now shows "Neon Companion setup is not complete" and does not start Neon while Neon requests the battery exemption and does not have it.
- **FRP policy.** `FactoryResetProtectionPolicy.Builder` leaves the account list null, and the policy then throws at `writeToParcel`. Fixed with an empty list. The emulator did not reach this code.
- **Two HOME starts for one Home press.** One UI starts the HOME activity two times in 50 ms, and the Samsung launcher resumes for approximately 15 ms in between. HomeActivity now applies the policies one time for each second at most.
- **Neon task structure.** The launcher activity of Neon (`MainInvisibleActivity`) is `singleInstance` and starts `MainActivity` in a second task. `FLAG_ACTIVITY_CLEAR_TASK` (§6.9 step 6) thus clears only the launcher task. An unlocked `MainActivity` task stays out of the locked list after a lock. Recents, the shade and the status bar are blocked for it anyway, and it survives the next exit from the kiosk.
- **Screen lock.** With a screen lock set, `setKeyguardDisabled` is refused, and the phone asks for the credential after each reboot. The kiosk phone must have the screen lock "None". QR provisioning starts from a factory reset, so this occurs only on a phone that is set up through adb.
- **adb while locked.** The "Allow USB debugging?" prompt is also blocked. Authorize the PC with "Always allow" in admin mode.
- **Debug only:** `DEBUG_RELEASE_OWNER` (§6.13).

### 11b. Wi-Fi screen (`user_wifi`), emulator results, 2026-12-15

Setup: API 35 emulator, debug build as device owner, config through DebugConfigReceiver. Secured and enterprise networks came from `cmd wifi add-fake-scan` (root shell), so no join of a secured network succeeded in this test.

| Check | Result |
|---|---|
| `user_wifi: false` | No button, no "wifi scan access" step, permission and location setting not changed. |
| `user_wifi: true` | "permission granted, location turned on" in the log. The process was not restarted. The second run reports "unchanged". |
| Lock task | WifiActivity is in the kiosk task, state `LOCKED`. The keyboard shows. |
| Join an open network | Added, connected in approximately 3 s, recorded, **Forget** shows. |
| Config change after that | The recorded network stays. A config entry with the same SSID takes it over, and it leaves with the entry. |
| Failed join of a config network that is not in range | "Could not connect." after 25 s. The network stays, and the phone goes back to the earlier network. |
| Wrong network type | "This network type needs the lab configuration." |
| Password form | Length check (8 to 63 for WPA2, 1 to 63 for WPA3). A join that fails shows "Could not connect. Check the password." and removes the network. |
| Forget | Removes the network and the record. |
| Home during a join | The attempt counts as failed and the added network is removed. |
| Long-press on the Wi-Fi button | Opens the PIN pad only. |
| Location off while the screen is open | "The network list is not available". Config and recorded networks show. A tap on the network that is already connected reports "Could not connect." after 25 s, because the name of the connected network is hidden. |
| Idle | The screen closes after 120 s. The next policy run turns location on again. |
| Wi-Fi off | **Turn Wi-Fi on** turns it on, and the list comes back. |

Open, for the S25: a join of a real WPA2 network with a correct and a wrong password, a WPA3 network, the Samsung keyboard in lock task mode, `setLocationEnabled` on One UI, and a network with a sign-in page.

## 12. Later (not in v1)

- Send the admin-mode IP address and status to an LSL stream or a simple HTTP endpoint, for setups with many kits.
- Copy a remote syslog or logcat ring buffer to a file that the researcher can export.
- A signed remote config, so that the config server is not a trust anchor.
