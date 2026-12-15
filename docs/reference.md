# Neon Kiosk reference

Operator tasks are in the [README](../README.md). This file is lookup material.

1. [Config keys](#1-config-keys)
2. [Provisioning QR payload](#2-provisioning-qr-payload)
3. [kioskqr.py commands](#3-kioskqrpy-commands)
4. [Admin mode and the admin menu](#4-admin-mode-and-the-admin-menu)
5. [Policies that the DPC applies](#5-policies-that-the-dpc-applies)
6. [Build and test](#6-build-and-test)

## 1. Config keys

There are two config sources:

- **QR config.** A JSON string under the key `config` in the admin extras of
  the provisioning QR code. The phone stores it at provisioning. It never
  changes after that.
- **Remote config** (optional). A JSON file that the phone gets from
  `config_url`. The phone stores the last good copy.

Config files are strict JSON. Comments are not permitted. The examples are
`config/kiosk.example.json` and `config/remote.example.json`.

### Top-level keys

"QR only" means that the phone ignores the key in the remote config.

| Key | Type | Default | Source | Meaning |
|---|---|---|---|---|
| `schema` | integer | `1` | both | Config format version. Only `1` is supported. |
| `pin_hash` | string | none | QR only | Hash of the admin PIN, from `kioskqr.py hash-pin`. With no hash, admin mode cannot be opened. |
| `neon_package` | string | `com.pupillabs.neoncomp` | QR only | Package name of the app that the kiosk runs. |
| `neon_cert_sha256` | string | none | QR only | SHA-256 of the signing certificate of Neon Companion, 64 hex digits. Mandatory for `neon_apk`. |
| `config_url` | string | none | QR only | HTTPS address of the remote config. |
| `config_token` | string | none | QR only | Sent as `Authorization: Bearer <token>` with the remote config request, and with each APK download that has the same scheme, host and port as `config_url`. |
| `allow_adb` | boolean | `false` | QR only | `false` disables USB debugging. Set `true` in each test config that you push through adb. |
| `allow_accounts` | boolean | `false` | QR only | `false` prevents account changes. `true` is necessary only for the Play Store path. |
| `user_wifi` | boolean | `false` | QR only | `true` shows a **Wi-Fi** button on the kiosk screen. A person who does not have the PIN can then add Wi-Fi networks. See "`user_wifi` and the Wi-Fi screen". |
| `neon_apk` | object | none | remote | Pinned Neon Companion APK. Omit it to use the Play Store. |
| `dpc_apk` | object | none | remote | Pinned DPC APK for the self-update. |
| `wifi` | array | `[]` | remote | Wi-Fi networks that the DPC adds to the phone. |
| `updates` | object | `{"mode": "postpone", "freeze": []}` | remote | OS update policy. |
| `supported_sdk_max` | integer | `37` | remote | The kiosk screen shows a warning when the Android API level is above this value. |
| `hide_packages` | array of strings | `[]` | remote | Packages that the DPC hides. The DPC and `neon_package` are never hidden. |
| `lock_task_extra_packages` | array of strings | `[]` | remote | More packages for the lock task allowlist. |
| `bounce_delay_s` | integer, 1 to 60 | `3` | remote | Seconds that the kiosk screen shows before Neon Companion starts. |
| `relock_after_s` | integer, 30 to 86400 | `600` | remote | Seconds of admin mode before the phone locks again. **Extend** adds the same time. |
| `screen_off_timeout_s` | integer, 15 to 86400 | `600` | remote | Screen timeout. |

### `neon_apk` and `dpc_apk`

```json
{
  "version_code": 494,
  "files": [
    {"url": "https://drive.usercontent.google.com/download?id=1qZQVOSMA2hLcUzxgsEOqzAUMFNlIMZ0Y&export=download&confirm=t", "sha256": "<64 hex digits>"}
  ]
}
```

- `version_code`: the DPC installs the files if the package is absent or older
  than this value. The APK must have this version code or a higher one.
- An install stops the app. Thus the phone replaces an installed package only
  in the maintenance window: between a boot and the first start of Neon
  Companion, and at **Refresh config**. A package that is absent is installed
  at each start of the kiosk screen.
- `files`: one entry for a single APK, more entries for split APKs. The first
  entry must be the base APK.
- `sha256` is the hash of the file, not of the certificate.
- The phone downloads the files through HTTPS. If a `url` has the same scheme,
  host and port as `config_url`, the phone sends `config_token` with the
  request. For each other `url`, the phone sends no authentication, so the
  file must be public.
- The phone never installs a version that is lower than the installed version.
- For `neon_apk`, the signing certificate of the base APK must be equal to
  `neon_cert_sha256`. If it is not, the phone does not install the files.
- After a failed install, the phone waits 5 minutes before the next automatic
  attempt. **Refresh config** starts an attempt immediately.
- The result of the last install is in admin mode, **Status**.
- A `url` can be a file in the Pupil Labs Google Drive folder. Use this form,
  with the file ID from the share link:
  `https://drive.usercontent.google.com/download?id=<file ID>&export=download&confirm=t`.
  Without `confirm=t`, Google Drive sends a warning page and not the file, and
  the hash check then fails. Google does not document this address form, and
  Pupil Labs can move or remove the file. Keep a copy of each APK that you pin.

### `wifi` entries

| Key | Use | Meaning |
|---|---|---|
| `ssid` | all | Network name. |
| `security` | all | `open`, `psk` or `eap`. |
| `password` | `psk`, `eap` | WPA passphrase (8 to 63 characters, or a key of 64 hex digits) or the EAP password. |
| `eap` | `eap` | `peap` or `ttls`. |
| `phase2` | `eap` | `mschapv2` or `pap`. |
| `identity` | `eap` | User name. |
| `anonymous_identity` | `eap`, optional | Outer identity. |
| `domain` | `eap` | Domain of the RADIUS server certificate. |
| `ca_pem` | `eap` | CA certificate in PEM format. It is large. Put it in the remote config. |

- Android rejects an `eap` network that has no `ca_pem` and no `domain`.
- The DPC changes the Wi-Fi networks only when the `wifi` list changes, when a
  network from the list is missing on the phone, or at **Refresh config**. A
  Home press with an unchanged config does not touch the networks.
- The DPC removes a network that it added when the network leaves the list.
- The DPC never changes a network that the operator added by hand.
- The DPC does not remove a network that a person added on the Wi-Fi screen.

### `user_wifi` and the Wi-Fi screen

With `user_wifi: true`, the kiosk screen shows a **Wi-Fi** button while the
phone is locked. The button opens a Wi-Fi screen that is part of the kiosk app.
The screen does not ask for the PIN. The phone stays in lock task mode, and
Neon Companion stays open. The screen closes after 120 seconds with no input.

The screen can do these things:

- It shows the connected network and if the network has internet access.
- It shows the networks in range, with the strongest network first.
- It connects to an open network, and to a WPA2-Personal or WPA3-Personal
  network after the person types the password.
- It connects to a network that is already saved. "managed" is a network from
  the `wifi` list. "saved" is a network that a person added on this screen or
  that the operator added by hand. The screen does not ask for a password for
  these networks and does not change them.
- **Forget** removes a network that a person added on this screen. The screen
  cannot remove other networks.
- If Wi-Fi is off, **Turn Wi-Fi on** turns it on.

The screen has these limits:

- No enterprise networks (802.1X, for example eduroam) and no WEP networks.
  The screen shows "not supported" for them. Put such a network in the `wifi`
  list.
- No sign-in pages (hotels, airports, guest networks). Android permits only
  the system to start its sign-in app, and the kiosk app has no browser. The
  screen shows "This network needs a sign-in page". Use a different network or
  a phone hotspot.
- No hidden networks.
- If the phone does not connect in 25 seconds, the screen shows "Could not
  connect" and removes the network that it added. The result is the same if
  the person leaves the screen before the phone connects.

A network from this screen stays on the phone when the `wifi` list changes. If
the `wifi` list gets an entry with the same name, the entry replaces the
network, and the network is then a network of the list.

Android gives the list of networks in range, and the name of the connected
network, only to an app that has the location permission, and only while
location is on. Thus, with `user_wifi: true`, the DPC gives itself the location
permission and turns location on. The DPC does not read the position of the
phone. With `user_wifi: false`, the DPC does not change the permission or the
location setting. If Android refuses the permission, the screen shows "The
network list is not available". The saved networks can then still be used.

`user_wifi` is a QR-only key, so that a remote config cannot turn the screen
on.

### `updates`

```json
{"mode": "postpone", "freeze": [{"start": "01-15", "end": "04-10"}]}
```

- `mode`: `postpone` holds each OS update for 30 days at most. `none` removes
  the policy. Use `none` to install an update.
- `freeze`: periods in which the phone installs no OS update. `start` and `end`
  are `MM-DD`. A period can go across the end of the year.
- Android limits: a freeze period is 90 days at most. Two periods must be at
  least 60 days apart. The Android documentation says that the policy has no
  effect on security updates.
- If Android rejects the freeze periods, the DPC applies `postpone` without
  them.

### Merge rules

- Effective config = QR config, with each remote key replaced by the remote
  value when the remote config contains that key.
- The merge always starts from the stored QR config. When you remove a key from
  the remote file, the QR value comes back.
- There is no deep merge. An object or an array (`wifi`, `updates`, `neon_apk`)
  is replaced as a unit.
- A key with the value `null` in the remote config gives the default.
- The phone ignores QR-only keys and unknown keys in the remote config and
  writes them to the log.
- The phone rejects a remote config that is not valid JSON, has a `schema`
  other than `1`, or has a bad value in a remote key. It then keeps the last
  good remote config.
- A QR config with a `schema` other than `1` makes the kiosk screen show
  "Config schema N is not supported". The phone then applies the defaults.
- A bad value in the QR config gets its default. The phone writes the problem
  to the log.
- A missing key gets its default.

### Remote config fetch

- HTTPS only. The phone does not follow a redirect to an address that is not
  HTTPS. The phone does not send `config_token` after a redirect to a
  different scheme, host or port.
- The phone gets the remote config in the maintenance window only: between a
  boot and the first start of Neon Companion, and at **Refresh config**. A
  later Home press never gets it. To apply a changed file on a phone, reboot
  the phone or tap **Refresh config**.
- In the window, the phone gets the config one time for each boot. The kiosk
  screen shows "Checking config..." and does not start Neon Companion until the
  fetch ends. After boot, the phone waits up to 20 seconds for a network.
- If the fetch fails, the phone uses the last good remote config and starts
  Neon Companion. It tries again after the next boot or at **Refresh config**.
- **Refresh config** opens the window again. The window closes at the next
  start of Neon Companion from the kiosk screen.
- The file size limit is 1 MiB.

## 2. Provisioning QR payload

`kioskqr.py build` writes this JSON into the QR code:

```json
{
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": "<applicationId>/org.neonkiosk.AdminReceiver",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": "<stable URL of the latest released DPC APK>",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": "<base64url, no padding, SHA-256 of the signing certificate>",
  "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": true,
  "android.app.extra.PROVISIONING_WIFI_SSID": "<optional>",
  "android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE": "WPA",
  "android.app.extra.PROVISIONING_WIFI_PASSWORD": "<optional>",
  "android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE": {"config": "<QR config JSON as a string>"}
}
```

- The checksum is of the signing certificate, not of the APK. It is the same
  for all DPC releases. The printed QR code continues to work while the
  download address serves the latest release.
- The stable download address is
  `https://github.com/<org>/<repo>/releases/download/dpc-latest/neon-kiosk.apk`.
  The phone downloads it with no authentication, so the release must be public.
- The three Wi-Fi extras are optional. The tool writes all three or none.
  Without them, the setup wizard asks the operator to select a network.
- `LEAVE_ALL_SYSTEM_APPS_ENABLED` keeps Settings and the Play Store available.
- The config is one string, because the admin extras carry only flat values
  reliably.

## 3. kioskqr.py commands

The tool needs Python 3.10 or later. Run it with [uv](https://docs.astral.sh/uv/),
which installs the one dependency (`segno`) automatically:

```
uv run tools/kioskqr.py <command> [options]
```

`checksum --apk` also needs `apksigner` from the Android SDK build-tools. Add
the build-tools directory to `PATH`, or set `ANDROID_HOME`.

### `hash-pin`

```
uv run tools/kioskqr.py hash-pin
```

Asks for the PIN two times and prints the `pin_hash` value. The PIN must have 4
to 16 digits. When standard input is not a terminal, the command reads the two
entries as two lines.

### `checksum`

```
uv run tools/kioskqr.py checksum --apk neon-kiosk.apk
uv run tools/kioskqr.py checksum --apk neoncomp.apk --hex
uv run tools/kioskqr.py checksum --cert-sha256 AB:CD:...
```

Prints the SHA-256 of a signing certificate.

- `--apk FILE`: reads the certificate from an APK with `apksigner`.
- `--cert-sha256 HEX`: converts a hex digest. Colons are permitted.
- Default output: base64url with no padding, for `build --checksum`.
- `--hex`: hex output, for `neon_cert_sha256`.

### `build`

```
uv run tools/kioskqr.py build --config config/lab.json --dpc-url URL --checksum CK
    [--app-id ID] [--wifi-ssid S --wifi-password P]
    [--max-bytes 1500] [--out qr.png] [--json-out qr.json]
```

Checks a QR config and writes the QR code as a PNG file.

| Option | Meaning |
|---|---|
| `--config FILE` | The QR config. |
| `--dpc-url URL` | The stable download address of the DPC APK. HTTPS only. |
| `--checksum CK` | The output of `checksum` for the DPC APK. |
| `--app-id ID` | The `applicationId` of the DPC. Default: `kioskApplicationId` in `gradle.properties`. The QR code and the APK must have the same ID. |
| `--wifi-ssid S`, `--wifi-password P` | A WPA network for the setup wizard. Give the two options together. |
| `--max-bytes N` | Payload limit. Default: 1500. The absolute limit of a QR code is 2953, but a code that dense is hard to scan from paper. |
| `--out FILE` | The PNG file. Default: `qr.png`. |
| `--json-out FILE` | Also writes the payload JSON, for inspection. |

The command stops with an error when:

- the config has an unknown key or a bad value;
- `pin_hash` is absent or does not have the correct format;
- a freeze period is longer than 90 days, or two periods are less than 60 days
  apart;
- `neon_apk` is present and `neon_cert_sha256` is absent;
- there is no `neon_apk`, `allow_accounts` is not `true` and there is no
  `config_url`. Without a pinned APK, Neon Companion comes from the Play Store,
  which needs a Google account. With a `config_url`, the tool gives a warning
  only, because `neon_apk` can be in the remote config;
- the payload is larger than `--max-bytes`. Move large keys to the remote
  config.

The command removes keys that are equal to their defaults and writes the config
as compact JSON. It prints the payload size and the QR version. It uses
error-correction level M if that does not make the QR code larger, else level L.

### `check-remote`

```
uv run tools/kioskqr.py check-remote --config config/remote.json
```

Checks a remote config: remote keys only, and the same value checks as `build`.
A QR-only key is an error here, because the phone ignores it.

## 4. Admin mode and the admin menu

To open admin mode, touch and hold the kiosk screen for 2 seconds, then enter
the PIN.

- After 5 wrong PINs in sequence, the PIN pad locks for 30 seconds. Each
  subsequent wrong PIN doubles the time, to a maximum of 1 hour. A reboot does
  not clear the lock.
- The PIN pad and the menu close after 60 seconds with no input.
- The phone asks for the PIN again each time that the menu comes back to the
  screen.
- Admin mode ends at the deadline (`relock_after_s`), at **Lock now**, or at a
  reboot.

An action that leaves the kiosk ends lock task mode. **Android then closes Neon
Companion. Stop the recording first.**

| Action | Leaves the kiosk | Function |
|---|---|---|
| **Wi-Fi** | Yes | Opens the Wi-Fi panel, or the Wi-Fi settings if the phone has no panel. |
| **Open Neon Companion unlocked** | Yes | Starts Neon Companion outside lock task mode, for sign-in and troubleshooting. |
| **Neon app info** | Yes | Opens the system app page of Neon Companion, for the battery and "Never sleeping apps" settings. |
| **Full Settings** | Yes | Opens the Settings app. |
| **Refresh config** | No | Gets the remote config, applies all policies and the Wi-Fi list, and starts pinned installs and updates. An update closes Neon Companion. |
| **Exit kiosk until reboot** | Yes | Admin mode with no deadline. The next reboot locks the phone. |
| **Change PIN** | No | Sets a new PIN on this phone. It has precedence over the PIN of the QR code. A new provisioning brings the QR PIN back. |
| **Status** | No | Read-only: versions, security patch, pending update, update policy, install results, config source and fetch time, IP addresses. |
| **Lock now** | No | Ends admin mode and shows the kiosk screen. |

While admin mode is active, the kiosk screen shows the remaining time and three
buttons: **Extend**, **Lock now** and **Admin menu**. The status bar and the
quick settings are available.

## 5. Policies that the DPC applies

The DPC applies the policies at provisioning, at boot, after an install, and
each time the kiosk screen starts. It reads the current state first and changes
only what is different. A failure in one step does not stop the other steps.
Each step writes a line to the log (tag `Policy`).

| Step | Policy |
|---|---|
| Home app | The kiosk screen is the persistent Home activity. |
| Lock task allowlist | The DPC, `neon_package` and `lock_task_extra_packages`. Admin mode does not change the list. |
| Lock task features | Home button and power menu. No notification shade, no quick settings, no Recents. |
| Keyguard | Disabled. This is not possible while the phone has a screen lock. |
| Status bar | Disabled, except in admin mode. |
| Stay on while plugged in | Off. |
| Screen timeout | `screen_off_timeout_s`. |
| User restrictions | No safe boot, no new users. No USB debugging unless `allow_adb`. No account changes unless `allow_accounts`. |
| Factory reset protection | Off, so that a recovery reset never asks for a Google account. |
| OS update policy | From `updates`. |
| Hidden packages | From `hide_packages`. The DPC shows a package again when it leaves the list. |
| Neon permissions | The DPC grants each runtime permission that Neon Companion requests. |
| Location for the Wi-Fi screen | Only with `user_wifi`: the DPC gives itself the location permission and turns location on. |
| Wi-Fi | From `wifi`. |

The DPC does not set these restrictions, on purpose:

- Factory reset: a recovery reset plus the QR code is the recovery path.
- Wi-Fi configuration: the operator changes Wi-Fi in admin mode.
- USB file transfer: researchers copy recordings through USB.

## 6. Build and test

```
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

- The build needs JDK 17 and the Android SDK (platform 35, build-tools 36.0.0).
  Put the SDK location in `local.properties` (`sdk.dir=...`) or in
  `ANDROID_HOME`.
- A release build needs the four `KIOSK_*` environment variables of README
  section 9, with `KIOSK_KEYSTORE` as the path of the keystore file.
- CI (`.github/workflows/build.yml`) builds and tests each push to `main`. A
  tag `v*` also makes a release with `neon-kiosk.apk`, `signature-checksum.txt`
  and `dpc_apk.json`, and updates the `dpc-latest` release.

Debug builds have three additions for tests:

- They permit cleartext HTTP for `config_url` and APK addresses.
- They accept a config through adb. The config replaces the QR config:

  ```
  adb shell am broadcast -a org.neonkiosk.DEBUG_SET_CONFIG \
      -n org.wti_brainworks.neonkiosk/org.neonkiosk.DebugConfigReceiver --es config '<json>'
  ```

  Set `"allow_adb": true` in such a config. If it is absent, the DPC disables
  USB debugging immediately. A debug build with no stored config keeps USB
  debugging on, so that you can send the first config.
- They can give up device owner through adb, so that a test phone does not
  need a factory reset:

  ```
  adb shell am broadcast -a org.neonkiosk.DEBUG_RELEASE_OWNER \
      -n org.wti_brainworks.neonkiosk/org.neonkiosk.DebugConfigReceiver
  ```

  The command shows the hidden packages again, enables the keyguard and the
  status bar, and erases the stored config. Then you can uninstall the app.
  Saved Wi-Fi networks, the location setting and the screen timeout stay.
