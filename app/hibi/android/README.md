# Hibi Android

| Build type | Package | Use |
| --- | --- | --- |
| `release` | `io.calcifer.hibi` | Owner-signed release for the distribution application ID. |
| `integration` | `io.calcifer.hibi.fixture` | Instrumentation and Gradle verification on disposable Android 16 and 17 emulators. |
| `design` | `io.calcifer.hibi.design` | Standalone UI preview with in-memory data. |

## Build and inspect

Use the checked-in Gradle wrapper and set `JAVA_HOME` to Eclipse Temurin 25 and `ANDROID_HOME` to the Android SDK. The Gradle daemon is pinned to the Adoptium JDK because the Android SDK `jlink` transform failed with GraalVM. The project targets and compiles against Android 17 and supports Android 16 and newer. Accept applicable SDK licenses before building. Android Studio is optional.

```sh
export JAVA_HOME=/absolute/path/to/jdk
export ANDROID_HOME=/absolute/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" 'platforms;android-37.0' 'build-tools;36.0.0' 'platform-tools'
./gradlew :app:assembleIntegration :app:assembleIntegrationAndroidTest
```

Run commands from `app/hibi/android/`. The integration APK and its instrumentation APK use the Android Debug signer for disposable emulators, not the owner signing key.

```sh
apk=app/build/outputs/apk/integration/app-integration.apk
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$apk"
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --print-certs "$apk"
```

## Explicit-target install, update, and removal

Use `adb devices -l` to identify the intended emulator or one owner-authorized phone. Set `serial` to that exact serial before issuing commands; do not use an implicit device. On a fresh device:

```sh
serial=emulator-5560   # Substitute the selected disposable emulator's serial.
adb -s "$serial" install "$apk"
adb -s "$serial" shell am start -n io.calcifer.hibi.fixture/io.calcifer.hibi.demo.MainActivity
```

On an owner-approved phone, use the signed release APK instead. Long-press unused Home space, choose **Widgets**, find **Hibi**, and add its widget. It should show **Hello World** in English or **Ciao mondo** in Italian, using Android's resource selection, and open Hibi when tapped. Use `adb -s "$serial" install -r "$apk"` to install a higher-version APK with the same signer and application ID without removing the widget.

For `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, compare the signing certificates of the new and installed APKs. Different hosts can use different debug keys. For `INSTALL_FAILED_VERSION_DOWNGRADE`, build with a higher `hibiVersionCode`. Do not silently uninstall to work around either error. With the device owner's approval, `adb -s "$serial" uninstall <application-id>` removes only the indicated app, its local data, and its widgets.

## Dedicated emulator profiles

Use throwaway Pixel 2 AVDs, x86-64 with KVM, Pixel Launcher (version code 907), default 1080×1920 portrait screen at 420 dpi and font scale 1.0, English (US), and light mode. Use only the default launcher workspace and never sign in. Command-line Tools 22.0, Platform-Tools 37.0.1 and Emulator 37.1.11 were used to generate the visual references. Use the same image revisions and SwiftShader renderer to reproduce the exact comparisons.

| AVD | OS | SDK image package (both revision 7) | Build ID / incremental |
| --- | --- | --- | --- |
| `hibi-api36` | Android 16 (API 36) | `system-images;android-36;google_apis_ps16k;x86_64` | `BE2A.250530.026.F3` / `13894323` |
| `hibi-api37` | Android 17 (API 37) | `system-images;android-37.0;google_apis_ps16k;x86_64` | `CE2A.260420.051.A3` / `16571990` |

```bash
cli="$ANDROID_HOME/cmdline-tools/latest/bin"
"$cli/sdkmanager" 'system-images;android-36;google_apis_ps16k;x86_64' 'system-images;android-37.0;google_apis_ps16k;x86_64'
for profile in '36 36' '37 37.0'; do
  read -r api platform <<< "$profile"
  printf 'no\n' | "$cli/avdmanager" create avd -n "hibi-api$api" -k "system-images;android-$platform;google_apis_ps16k;x86_64" -d pixel_2
done
```

SDK Manager may now offer a newer revision under the same package ID. Check the installed `source.properties` and keep reference images in a dedicated SDK; do not overwrite an existing personal SDK image. Google's versioned revision-7 archives are [API 36](https://dl.google.com/android/repository/sys-img/google_apis/x86_64-ps16k-36_r07.zip) and [API 37.0](https://dl.google.com/android/repository/sys-img/google_apis/x86_64-ps16k-37.0_r07.zip). If necessary use a separate SDK with the revision-7 image contents at `system-images/android-<platform>/google_apis_ps16k/x86_64/` before creating the AVD. The runner checks the guest build ID, incremental version, and Pixel Launcher version code before changing emulator state.

Boot each in a separate terminal on an unused emulator port (examples below). Wait until `adb -s SERIAL shell getprop sys.boot_completed` prints `1`, and confirm `adb -s SERIAL shell getprop ro.build.version.sdk` is 36 or 37. Allow first-boot setup to finish without adding an account; return to Home before testing.

```sh
"$ANDROID_HOME/emulator/emulator" -avd hibi-api36 -port 5560 -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader -memory 3072
"$ANDROID_HOME/emulator/emulator" -avd hibi-api37 -port 5562 -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader -memory 3072
```

## Offline widget and visual verification

Use an explicitly selected, disposable AVD. These tasks can reset the test APKs and Pixel Launcher state on that AVD. They do not start network services. Run the widget checks separately from authenticated integration.

```sh
./gradlew :app:verifyWidget -PhibiEmulatorSerial=emulator-5560 -PhibiAvdProfile=hibi-api36
./gradlew :app:verifyWidget -PhibiEmulatorSerial=emulator-5562 -PhibiAvdProfile=hibi-api37
```

The default run requires `en-US` and compares against the approved English screenshots. To verify Italian on either AVD, set **Italian (Italy)** as the primary system language in Android Settings, leave Hibi set to follow the system, and rerun `:app:verifyWidget --widget-locale=it-IT` with the same target options. Review `app.png` and `widget.png` in the `verify-it-IT-*` report; Italian screenshots are not compared against the English references. Return the AVD to `en-US` before running reference capture, in-place update, or integration checks.

For an in-place update, run `./gradlew :app:retainWidgetUpdateApk -PhibiVersionCode=1` to save the older test APK separately. Then run `./gradlew :app:verifyWidgetUpdate -PhibiVersionCode=2` with the same `hibiEmulatorSerial` and `hibiAvdProfile` options, once for each profile. The task checks the APK signer, increasing version code, existing widget ID, re-render and tap behavior. Do not run it on a physical phone.

Reports and screenshot candidates are written under `app/build/reports/hibi-widget/`. Use `:app:captureWidgetReferences` with the same target options to capture candidates; review the crops and deliberately copy approved references into `build-logic/src/test/resources/widget-references/hibi-apiNN/`. A capture is not a visual pass. Use `:app:checkHibiBuildLogic` for host-side checks, including detection of changed pixels.

Run the checks sequentially and use AVDs without an enabled prototype or owner Hibi APK: those APKs share the widget picker label. The reports distinguish signed-out app and widget outcomes. The app capture excludes the status and navigation bars; the widget crop excludes rounded corners and Home wallpaper. Use `:app:lintIntegration` for static Android checks.

## Historical prototype verification

The independent verification rerun built and inspected version 1. The APK was debug-signed (`CN=Android Debug`, verified APK Signature Scheme v2), was debuggable, had no `INTERNET` permission, and reported `io.calcifer.hibi.demo`, minimum API 36, and compile and target API 37. `assembleDebug`, `assembleDebugAndroidTest`, and `lintDebug` passed. Lint reported eight warnings (dependency versions and manifest metadata), with no errors.

| AVD | Run | Functional result | Visual result |
| --- | --- | --- | --- |
| Android 16 (API 36) | `build/verification/hibi-api36/verify.2ll9Gm/` | Clean install offline; launcher label and Compose UI passed; picker add, widget text and tap passed | App 810×640 and widget 304×157 exactly matched reviewed references |
| Android 17 (API 37) | `build/verification/hibi-api37/verify.4xXOZT/` | Clean install offline; launcher label and Compose UI passed; picker add, widget text and tap passed | App 810×640 and widget 407×133 exactly matched reviewed references |

API 36 in-place update: `build/verification/hibi-api36/update.O8LUhu/`. The installed APK and its version-2 replacement had the same certificate. The widget ID was unchanged, and tapping the existing widget opened the updated activity. The receiver refreshes existing Glance widgets on package replacement; the test waits for the refresh so starting instrumentation does not interrupt it. The Android 17 picker required selecting the center of the identified widget-details row because UI Automator 2.3 could not consistently select its virtual Add button directly.

Negative visual check: `build/verification/negative.M6frYu/`. A visible rectangle painted over a copy of the API 37 widget capture changed 1,230 pixels. The comparator exited 1 and produced a readable `diff.png` highlighting exactly that rectangle. That run used the now-retired prototype references. The current reviewed references are under `build-logic/src/test/resources/widget-references/`.

## Owner-operated Android 16 phone check

**Passed separately from the emulator checks.** The owner used a Samsung SM-A546B running Android 16 (API 36) with One UI Home (`com.sec.android.app.launcher`). The version-1 debug prototype was installed via USB ADB; the installed APK matched the preserved prototype by SHA-256. The owner confirmed that Hibi was available in the widget picker, showed `Hello World` on the Home screen and opened the Hibi activity showing `Hello World` when tapped. No Android 17 physical phone is required.

For repeat runs, follow the explicit install and widget steps above on an owner-authorized phone only. If device policy blocks installation, record the blocker without changing security settings. Do not capture an account, credentials, or a personal desktop.

## Signed release APK

[`signing/owner-keystore.sops.yaml`](signing/owner-keystore.sops.yaml) holds the new release keystore and its unlock password as SOPS + Age ciphertext. The file's `certificateSha256` is public metadata for the new signing baseline. The approved recipient is the repo's existing SOPS Age recipient; anyone who can decrypt this file can sign a Hibi release. Keep the Age private identity and decrypted material outside Git. Do not enable signing in ordinary test builds or expose signing inputs in logs, Gradle properties, or command arguments.

The first APK with the final ID `io.calcifer.hibi` installs alongside the legacy `io.calcifer.hibi.demo.phone` even when signed with the same owner certificate. Keep the old app available for account linkage. Do not install or publish a new-ID build with the legacy callback, or change production Digital Asset Links before the separately approved Google Sign-In acceptance. Local credentials, preferences and widget placements are not transferred. Later releases with `io.calcifer.hibi` can update it in place with the same signer and a higher version code.

With an authorized SOPS identity, configured Android SDK, and the documented JDK, run from `app/hibi/android/`. Replace `4` with the intended version code for later releases. This Bash example keeps decoded material in a private temporary directory and removes it when the build exits:

```bash
(
  set -eu
  umask 077
  signing_dir=$(mktemp -d)
  trap 'for f in inputs.json owner.p12; do [ ! -e "$signing_dir/$f" ] || unlink "$signing_dir/$f"; done; rmdir "$signing_dir"' EXIT
  sops decrypt --output-type json --output "$signing_dir/inputs.json" signing/owner-keystore.sops.yaml
  python3 - "$signing_dir" 4 <<'PY'
import base64, json, os, subprocess, sys
from pathlib import Path
p = Path(sys.argv[1]); payload = json.loads((p / 'inputs.json').read_text())
assert payload['format'] == 'hibi-android-signing-v1'
key = p / 'owner.p12'
with key.open('xb') as f:
    f.write(base64.b64decode(payload['data']['keystorePkcs12'], validate=True))
env = dict(os.environ, HIBI_RELEASE_KEYSTORE=str(key), HIBI_RELEASE_KEY_ALIAS=payload['alias'],
           HIBI_RELEASE_STORE_PASSWORD=payload['data']['password'],
           HIBI_RELEASE_KEY_PASSWORD=payload['data']['password'],
           HIBI_RELEASE_CERT_SHA256=payload['certificateSha256'])
subprocess.run(['./gradlew', ':app:assembleSignedRelease', '-PhibiIssuer=https://auth.calcifer.tech',
                '-PhibiApi=https://hibi.calcifer.tech', '-PhibiLinkOrigin=https://hibi.calcifer.tech',
                f'-PhibiVersionCode={int(sys.argv[2])}'], env=env, check=True)
PY
)
```

The task signs and verifies `app/build/outputs/apk/signed-release/hibi-release.apk`, including the application ID, version code, non-debuggable manifest, and certificate fingerprint. It never substitutes the debug key. `assembleRelease` alone builds an unsigned inspection APK. Neither command installs or publishes anything.

## Language and catalog updates

In a signed-in Hibi session, open **Account → Language** to choose **Follow system**, **English**, or **Italiano**. This is the same preference as **Android Settings → App languages → Hibi** and does not change the device language. Without an override, Hibi uses the first supported language in the device's language preferences. Italian and English are available, with English as the fallback. The selection is independent of sign-in and is usable offline on a fresh install. The system widget greeting uses packaged Android resources; names, notes, and text on the external login page are not translated by the Hibi catalog.

Both catalog snapshots are included in the APK. To inspect the bundled Italian revision, run `unzip -p "$apk" assets/hibi-localization/it.json | jq '{locale,schemaVersion,revision}'`; use `en.json` for English. A configured Hibi app uses its newest valid local copy immediately and checks for new wording in the background on foreground entry or a language change. The design build always uses its snapshot and does not fetch catalogs. See [backend operations](../backend/OPERATIONS.md) for catalog publication and rollback; a wording-only backend release does not require distributing a new APK.

## Appearance

Open **Account → Theme** in Hibi or Hibi Design. Choose **Follow system** (default), **Light**, or **Dark** under **Mode**. Below it, choose a **Palette**: **Terra** (Earth and the default), **Forest**, **Sun**, **Mercury**, **Venus**, **Moon**, **Mars**, **Jupiter**, **Saturn**, **Uranus**, or **Neptune**. Scroll the dialog to see all eleven palettes and reach **Done**.

Both choices apply immediately to Hibi’s native screens, dialogs, and system bar icons while the dialog stays open for preview. **Follow system** resumes matching Android without changing the selected palette. Both choices are saved only on that app installation; they do not change Android’s display setting, sync to the Hibi account, or recolor the launcher widget.

## Interactive design build

In Android Studio, choose the **design** build variant of `app` and select your emulator or an authorized device. The single **Hibi Design** launcher entry (`io.calcifer.hibi.design`) opens Shopping with two sample spaces and in-memory carts. No sign-in, server, certificate, browser setup, or USB forwarding is required. It is debuggable for Live Edit and installs separately from the signed owner APK. Edits are lost when the preview closes; invitation issuance and sharing are not supported.

With an active space, open **Shopping** and use the lower-right **Actions** wheel to create a cart or add an item. The list expands one cart at a time without leaving Shopping. Long-press a cart or item for removal options; confirm explicitly before deleting an entire cart. The bottom-center **Sections** wheel changes sections independently.

To build the design instrumentation APK, run `./gradlew :app:assembleDesignAndroidTest -PhibiTestBuildType=design`. Integration remains the default instrumentation target.

The production Shopping APK uses the migrated Hibi backend through the existing Cloud Hibi ingress. The design preview does not contact the backend.

The checked-in `hibi-shopping-catalog.zip` APK asset contains the exact published v1 revision 2 manifest (SHA-256 `a11e44e1c8e68019d8c5daef6ad374e935af235d62ca840cbdaa723b1a879264`) and its 41 digest-addressed objects. APK builds do not regenerate this seed. Shopping revalidates against the configured Hibi origin when opened or resumed, and keeps the most recent complete verified snapshot available offline.

## Authenticated session integration

Start both pinned disposable AVDs in airplane mode with Wi-Fi off, with no personal accounts. Select their exact ADB serials (substitute yours if using different ports):

```sh
./gradlew --offline :app:verifyIntegration -PhibiIntegrationSerials=emulator-5560,emulator-5562
```

Gradle prepares isolated Redis, PostgreSQL, the real Rust issuer and API on the host, then runs instrumentation on the selected devices. It cleans up services, app/browser test state and temporary test trust on normal completion or handled failure. Only use these tasks on disposable AVDs. Before running, check that no other integration run owns localhost port 18443 and that no leftover ADB forwarding remains on either selected AVD. The task refuses to take over an existing mapping. After a forced termination, verify which resources belong to that run before removing any leftover containers, test apps, forwarding, or CA files. Prerequisites include local Docker with the pinned cached Redis and PostgreSQL images, OpenSSL, `htpasswd`, Rust/Cargo with offline dependencies, and the documented Android SDK tools. The task never pulls service images or contacts production. Logs and cropped evidence go under `app/build/reports/hibi-integration/`; host-side checks run with `:app:checkHibiBuildLogic`.

On these disposable AVDs, the runner temporarily enables Chrome automation to suppress the password-save prompt. It refuses to overwrite an existing Chrome command line and removes only its own file at teardown. The tests still submit the issuer's real login and offline consent forms. To diagnose repeated consent separately from Shopping and space operations, add `-PhibiIntegrationConsentOnly=true`. The `offline-consent` report is not a full integration verdict.

The suite checks both public catalogs and their conditional responses over the fixture HTTPS origin. It then simulates a newer publication through the disposable proxy and checks that reopening Hibi applies the new wording without reinstalling and that the wording survives a process restart. It also checks sign-in and denial, protected and shared spaces, silent restoration, and refresh coordination and recovery. Results include Android verdicts and allowlisted issuer/API observations, not browser logs, passwords, invite codes, or tokens.

## Migration from the prototype commands

The prototype APK variants and scripts below are retired. Gradle no longer uses the old `verification/` directory.

| Prototype command | Gradle replacement |
| --- | --- |
| `assembleDebug` or `assembleFixture` | `:app:assembleIntegration` |
| `assemblePhoneTest` | `:app:assembleSignedRelease` (owner signing required) |
| `verification/authenticated.py` | `:app:verifyIntegration` |
| `verification/run.sh` | `:app:verifyWidget`, `:app:captureWidgetReferences`, `:app:verifyWidgetUpdate` |
