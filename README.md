# Neon Kiosk

## 1. What this is

Neon Kiosk is a small Android app that makes a Samsung Galaxy S25 a
single-purpose Neon Companion phone. The app is the device owner of the phone.
Android calls such an app a device policy controller (DPC). An operator
provisions the phone with a printed QR code. After that, the phone shows only
Neon Companion. A PIN opens an admin mode for Wi-Fi changes and maintenance.
There is no server and no fleet management.

Lookup material (config keys, QR payload, tool commands, admin menu, policies)
is in [docs/reference.md](docs/reference.md).

## 2. Provision a phone

You need the printed QR code from the lab binder and a Wi-Fi network with
internet access.

1. Do a factory reset of the phone.
2. Tap the welcome screen 6 times in the same place. The QR code scanner opens.
3. Connect to Wi-Fi if the phone asks.
4. Scan the QR code. The phone shows notices that your organization manages
   the device (Samsung Knox). Accept them.
5. Wait for the kiosk screen. The phone downloads and installs the kiosk app
   and then Neon Companion. This can take some minutes. Then the kiosk screen
   shows "Neon Companion setup is not complete".
6. Open admin mode (section 3), then tap **Open Neon Companion unlocked**.
   - At "Stop optimizing battery usage?", tap **OK**.
   - At "Storage permission", tap **OK**, then **Use this folder**, then
     **Allow**.
   - Sign in to Pupil Cloud with **email and password**. Do not use the Google
     sign-in.
7. Connect the Neon module one time. When the phone asks for USB access, select
   the "always" option, then accept.
8. Press Home. On the kiosk screen, tap **Admin menu**, enter the PIN, then tap
   **Neon app info**. Set the battery use to "Unrestricted". Add Neon Companion
   to "Never sleeping apps".
9. Press Home, then tap **Lock now**.

If step 2 does not open the scanner, the phone is not in the factory-reset
state. Do step 1 again.

## 3. Daily use

- The Home button shows the kiosk screen for a few seconds. Then Neon Companion
  comes back.
- To open admin mode, touch and hold the kiosk screen for 2 seconds. Then enter
  the PIN.
- The power menu is available. Use it to shut down the phone.
- Admin mode locks again automatically after 10 minutes (`relock_after_s`). A
  reboot always locks the phone.
- **An admin action that leaves the kiosk closes Neon Companion. Stop the
  recording first.**

To change the Wi-Fi network without the PIN (only if the QR config has
`user_wifi: true`):

1. Press Home. The kiosk screen shows a **Wi-Fi** button.
2. Tap **Wi-Fi**.
3. Tap the name of the network. If the network is not in the list, tap **Scan
   again**.
4. If the phone asks for the password, type it, then tap **Connect**.
5. Wait for "Connected to (name)". If the phone shows "Could not connect",
   do steps 3 and 4 again.
6. Tap **Back**. Neon Companion comes back after a few seconds.

The Wi-Fi screen does not close Neon Companion, but a change of the network
can interrupt a stream. The screen cannot use a network that needs a sign-in
page (for example in a hotel) or an enterprise network. Use a phone hotspot for
these. The details are in
[docs/reference.md](docs/reference.md#user_wifi-and-the-wi-fi-screen).

Messages on the kiosk screen:

| Message | Meaning |
|---|---|
| Returning to Neon Companion... N | Normal. Neon Companion starts in N seconds. |
| Hold for admin mode | You touch the screen. Hold for 2 seconds to open the PIN pad. |
| Checking config... | The phone gets the remote config. This occurs after a boot, before the first start of Neon Companion, and at **Refresh config**. It usually takes a few seconds, and 1 minute at most. |
| Installing ... | The phone downloads and installs a pinned APK. Wait. An update occurs only after a boot or at **Refresh config**. |
| Neon Companion setup is not complete | Neon Companion did not have its first start outside the kiosk. Do steps 6 to 9 of section 2. |
| Neon Companion not installed | No pinned APK is installed. The line below shows the last install error. |
| Admin mode, locks again in mm:ss | Admin mode is active. **Extend** adds time. **Lock now** ends admin mode. |
| Not provisioned (not device owner) | The app is not the device owner. Provision the phone (section 2). |
| Config schema N is not supported | The QR code is for a different app version. Build a new QR code (section 4). |
| Android N is not in the supported list | See section 7. |
| System update pending since (date) | See section 7. |
| The ... install failed | Open admin mode, then **Status**, and read the install result. |

## 4. Change the config

The phone has two config sources. The QR config comes from the QR code and
never changes after provisioning. The remote config is a JSON file on a web
server (`config_url`). It can replace the Wi-Fi list, the APK pins, the update
policy and the timing values. The key list is in
[docs/reference.md](docs/reference.md#1-config-keys).

### Change the remote config

1. Edit your remote config file. Use `config/remote.example.json` as the model.
2. Check the file:
   `uv run tools/kioskqr.py check-remote --config config/remote.json`
3. Upload the file to the address in `config_url`.
4. On each phone: reboot the phone, or open admin mode and tap **Refresh
   config**.

The phone checks for a new remote config and for pinned updates at two times
only:

- between a boot and the first start of Neon Companion;
- at **Refresh config**.

The phone does not check at a later Home press. An install stops Neon
Companion, and a new Wi-Fi list can interrupt the network. Each of these can
end a recording or a stream. Thus a changed file on the server has no effect on
a phone until you reboot the phone or tap **Refresh config**.

### Build a new QR code

Do this for a change of a QR-only key (for example `config_url` or `allow_adb`).
Each phone must then be provisioned again (section 2).

1. Copy `config/kiosk.example.json` to `config/lab.json`. Git ignores this file.
2. Make the PIN hash: `uv run tools/kioskqr.py hash-pin`. Put the result in
   `pin_hash`. Put the PIN in the lab password manager.
3. Edit the other keys.
4. Get the checksum of the signing certificate. It is in the file
   `signature-checksum.txt` of each release.
5. Build the QR code:

   ```
   uv run tools/kioskqr.py build --config config/lab.json \
       --dpc-url https://github.com/<org>/<repo>/releases/download/dpc-latest/neon-kiosk.apk \
       --checksum <content of signature-checksum.txt> \
       --out qr.png
   ```

6. If the tool reports that the payload is too large, move large keys to the
   remote config.
7. Print `qr.png` together with the 9 steps of section 2. Put the paper in the
   lab binder. The QR code contains secrets.

## 5. Update Neon Companion

Pupil Labs recommends regular app updates. With a pinned APK, the phone gets no
updates from the Play Store. The lab must do them.

1. Check the Pupil Labs compatible-devices page for the app version and the
   Android version.
2. Get the Neon Companion APK.
3. Get the version code: `aapt2 dump badging neoncomp.apk` shows `versionCode`.
   `aapt2` is in the Android SDK build-tools directory.
4. Get the file hash: `sha256sum neoncomp.apk`.
5. Make sure that the signing certificate is the same as before:
   `uv run tools/kioskqr.py checksum --apk neoncomp.apk --hex`. The result must
   be equal to `neon_cert_sha256` in the QR config.
6. Get an HTTPS address for the APK. There are two alternatives:
   - Use the file in the Pupil Labs Google Drive folder. The address form is
     in `docs/reference.md`, section "`neon_apk` and `dpc_apk`". To make sure
     that the address gives the same file, download it with `curl -L -o test.apk
     "<address>"` and compare `sha256sum test.apk` with the hash of step 4.
   - Upload the APK to a web server that the phones can get to. If the address
     has the same scheme, host and port as `config_url`, the phone sends
     `config_token` with the download. For each other server, the phone sends
     no authentication, so the file must be public there. Do not put the APK
     in a public place of your own: it is the property of Pupil Labs.
7. Change `neon_apk` in the remote config: `version_code`, `url` and `sha256`.
8. Do the steps of "Change the remote config" in section 4.

The install closes Neon Companion. Stop the recording before you tap **Refresh
config**. The phone installs an update of Neon Companion only after a boot,
before the first start of Neon Companion, or at **Refresh config**. If Neon
Companion is absent, the phone installs it at each start of the kiosk screen.
The phone never installs a lower version code than the installed one.

## 6. Update the DPC

1. Push a tag with the form `v1.2.0`. CI builds the release, signs it, and
   updates the `dpc-latest` release. New phones get this version from the QR
   code.
2. Download `dpc_apk.json` from the release.
3. Copy its `dpc_apk` object into the remote config.
4. Do the steps of "Change the remote config" in section 4. The phone installs
   the update and shows the kiosk screen again. The phone stays locked.

As for Neon Companion, the phone installs a DPC update only after a boot,
before the first start of Neon Companion, or at **Refresh config**.

A phone with no `config_url` cannot get the update this way. For such a phone,
use `adb install -r neon-kiosk.apk` (this needs `allow_adb: true` in the QR
config), or provision the phone again.

## 7. Install an OS update

The app delays OS updates. It cannot block them indefinitely. These are limits
of Android:

- The postpone policy holds each update for 30 days at most. Then the system
  asks the user to install it.
- The Android documentation says that the policy has no effect on security
  updates.
- A freeze period (`updates.freeze`) is 90 days at most. Two freeze periods must
  be at least 60 days apart.

Warnings on the kiosk screen:

- **System update pending since (date)**: an update is available and the policy
  holds it. Plan the update before the 30 days end.
- **Android N is not in the supported list**: the phone runs an Android version
  above `supported_sdk_max`. Check the Pupil Labs compatible-devices page. If
  Pupil Labs supports the version, increase `supported_sdk_max` in the remote
  config.

To install an update:

1. Check the Pupil Labs compatible-devices page. Continue only if the new
   Android version is supported.
2. Set `updates.mode` to `none` in the remote config and upload it.
3. On the phone: open admin mode, then tap **Refresh config**. A Home press
   alone does not get the new config.
4. Tap **Exit kiosk until reboot**. An update can take more time than admin
   mode usually gives.
5. On the kiosk screen, tap **Admin menu**, enter the PIN, then tap **Full
   Settings**.
6. Open "Software update" and install the update. The phone restarts and is
   locked again.
7. Set `updates.mode` to `postpone` again and upload the remote config.
8. On the phone: open admin mode, then tap **Refresh config**.

## 8. Recover a phone

Use this procedure for a lost PIN or a phone that is in a bad state. The
procedure deletes all data on the phone, also recordings that are not yet in
Pupil Cloud.

1. Switch off the phone.
2. Connect the phone to a computer with a USB cable.
3. Hold the Volume Up key and the Power key until the recovery menu shows.
4. Select "Wipe data/factory reset" with the volume keys. Confirm with the
   Power key.
5. Select "Reboot system now".
6. Provision the phone again (section 2).

The app keeps factory reset protection off. Thus the phone does not ask for a
Google account after the reset.

## 9. Secrets and where they are

Keep these items in the lab password manager:

- The signing keystore (`neon-kiosk.jks`) and its passwords. If the keystore is
  lost, the provisioned phones can never get a DPC update.
- The admin PIN.
- `config_token`.
- The Wi-Fi credentials.

Keep the printed QR code in the lab binder. A person who has the paper can read
the Wi-Fi passwords, `config_token` and `pin_hash`.

The CI release needs four repository secrets: `KIOSK_KEYSTORE_B64` (the
keystore file in base64), `KIOSK_KEYSTORE_PASSWORD`, `KIOSK_KEY_ALIAS` and
`KIOSK_KEY_PASSWORD`.

Do not commit the keystore or a config file with real values. Git ignores
`config/*.json` except the examples.

## 10. Create the keystore (one time only)

After the first phone is provisioned, the `applicationId` and the signing key
are permanent. Set `kioskApplicationId` in `gradle.properties` first.

1. Create the keystore:

   ```
   keytool -genkeypair -v -keystore neon-kiosk.jks -alias neonkiosk -keyalg RSA -keysize 4096 -validity 36500
   ```

2. Put the keystore file and the passwords in the lab password manager.
3. Encode the file for CI: `base64 -w 0 neon-kiosk.jks`.
4. Add the four repository secrets of section 9. `KIOSK_KEY_ALIAS` is
   `neonkiosk`. `keytool` asks for one password only, so
   `KIOSK_KEY_PASSWORD` has the same value as `KIOSK_KEYSTORE_PASSWORD`.

## 11. Design notes

**Why device owner and lock task mode.** A device owner can start lock task
mode with no user prompt. It can also install apps silently, add Wi-Fi
networks, grant permissions and set an update policy. An ordinary app cannot do
these things. Lock task mode is the Android kiosk function. It removes Recents,
the notification shade and all apps that are not on the allowlist. The phone
needs no root and no custom firmware.

**Why there is no MDM server.** The lab has a small number of phones. A
printed QR code and one optional JSON file on a web server are sufficient. A
person can provision a phone with no host tools and no account.

**Why an action that leaves the kiosk closes Neon Companion.** Admin mode ends
lock task mode with `stopLockTask()` from the kiosk task. Android then closes
all other locked tasks, and Neon Companion is one of them. The alternative is
to remove packages from the allowlist, but Android then terminates the tasks of
those packages, which include the kiosk task that shows the admin menu.

**Why a Home press never starts an update.** An install stops the app that it
replaces, and a new Wi-Fi list can reconnect the network. During a recording or
a stream, each of these loses data. The phone thus does this work only between
a boot and the first start of Neon Companion, and when the operator taps
**Refresh config**.

**Security model.**

- The trust anchors are the printed QR code and the server behind `config_url`.
- The PIN stops casual access by participants. It does not stop a person who
  has the QR code: an offline search can find a numeric PIN from its hash. The
  PIN lockout has the same limit.
- Protect `config_url` with `config_token`, or serve it only on the lab
  network. An open URL publishes the Wi-Fi credentials.
- The phone sends `config_token` only to the scheme, host and port of
  `config_url`.
- A compromised config server can change Wi-Fi, the update policy and the APK
  pins. It cannot change the PIN, enable adb, turn on the Wi-Fi screen
  (`user_wifi`), change `config_url`, or install a Neon APK that is not signed
  with the `neon_cert_sha256` certificate. Android rejects a DPC update that is
  not signed with the DPC key.
- Do not put a personal eduroam credential in a config. Use a device credential
  or a guest credential.
