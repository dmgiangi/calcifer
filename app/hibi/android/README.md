# Hibi Android

| Build type | Package | Use |
| --- | --- | --- |
| `release` | `tech.calcifer.hibi` | Owner-signed release for the distribution application ID. |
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

The first APK with the final ID `tech.calcifer.hibi` is a separate install from both the legacy browser app (`io.calcifer.hibi.demo.phone`) and the earlier Google Sign-In pilot (`io.calcifer.hibi`), even with the same signer. The legacy browser callback and account-linking path are retired. Local credentials, preferences and widget placements are not transferred. Later releases with `tech.calcifer.hibi` can update it in place with the same signer and a higher version code.

With an authorized SOPS identity, configured Android SDK, and the documented JDK, run from `app/hibi/android/`. For a local build, set `hibiGoogleClientId` to the configured public Google Web client ID (not the Android client ID). To sign an unsigned universal APK from an earlier Play workflow run instead, export `HIBI_UNSIGNED_APK=/absolute/path/to/hibi-play-1001-universal-unsigned.apk`; this signs the downloaded APK without rebuilding it or replacing its Google configuration. In either case replace `16` below with the intended APK version code (`1001` in the download example). This Bash example keeps decoded material in a private temporary directory and removes it when the build exits:

```bash
(
  set -eu
  umask 077
  signing_dir=$(mktemp -d)
  trap 'for f in inputs.json owner.p12; do [ ! -e "$signing_dir/$f" ] || unlink "$signing_dir/$f"; done; rmdir "$signing_dir"' EXIT
  sops decrypt --output-type json --output "$signing_dir/inputs.json" signing/owner-keystore.sops.yaml
  python3 - "$signing_dir" 16 <<'PY'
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
args = ['./gradlew', ':app:assembleSignedRelease', f'-PhibiVersionCode={int(sys.argv[2])}']
if apk := os.environ.get('HIBI_UNSIGNED_APK'):
    args.append(f'-PhibiUnsignedApk={Path(apk).resolve(strict=True)}')
subprocess.run(args, env=env, check=True)
PY
)
```

The task signs and verifies `app/build/outputs/apk/signed-release/hibi-release.apk`, including the application ID, version code, non-debuggable manifest, and certificate fingerprint. It never substitutes the debug key. `assembleRelease` alone builds an unsigned inspection APK. Neither command installs or publishes anything.

## Google Play handoff (not authorized for submission)

Keep using `:app:assembleSignedRelease` for local owner APKs. For Play, use the manual [Build Hibi for Google Play](../../../.github/workflows/build-hibi-play.yaml) workflow. It builds and signs an AAB without contacting Play Console or starting a test track.

1. In GitHub **Settings → Environments**, configure `hibi-play` for `master` only. Use a dedicated RSA upload key (2048 bits or more) in a password-protected PKCS#12 keystore. If Play already has an upload certificate for Hibi, use its matching upload key. Keep a secure backup and do not commit the keystore.
2. Set the environment secrets `HIBI_PLAY_UPLOAD_KEYSTORE_BASE64` (base64 of the `.p12`) and `HIBI_PLAY_UPLOAD_STORE_PASSWORD`, and the environment variable `HIBI_PLAY_UPLOAD_KEY_ALIAS`. These sign only the AAB. For the USB-test APK, set the separate environment secrets `HIBI_OWNER_KEYSTORE_BASE64` and `HIBI_OWNER_STORE_PASSWORD` from the decrypted `data.keystorePkcs12` and `data.password` fields of [`signing/owner-keystore.sops.yaml`](signing/owner-keystore.sops.yaml). Do not upload the Age private identity. The workflow verifies the APK signer against `certificateSha256` from the owner signing file and needs no Play Console credentials.
3. Select **Actions → Build Hibi for Google Play → Run workflow** on `master`. No version input is needed: `versionCode` is `1000 + GITHUB_RUN_NUMBER` and `versionName` is `0.1.<versionCode>`. A retry keeps the same code; start a new run for a new Play version. The workflow does not check which codes are already in Play Console.
4. Download `hibi-play-<versionCode>.aab` and `hibi-play-<versionCode>-universal-owner.apk` from the draft GitHub release linked in the run summary, or from the `hibi-play-<versionCode>-attempt-<attempt>` Actions artifact. Actions artifacts expire after 14 days and are downloadable by signed-in readers of this public repository; keep private tests on local APKs. The GitHub release stays a draft.
5. For a final USB test, install the owner-signed universal APK with `adb -s <serial> install -r <apk>`. It was generated from the same AAB and can update the owner-signed app without clearing its data when its version code is higher. This tests the app code, not Play's delivery or signing. After testing, manually upload **the AAB**, not the APK, to the intended Play test track.

Preparing an AAB does not authorize Play submission. Keep the public site free of Store links until a listing is actually available.

- **Data safety:** Inventory the exact release artifact, dependencies, SDKs and backend before answering the [Data safety form](https://support.google.com/googleplay/android-developer/answer/10787469). Start with User IDs (provider subject and internal Hibi ID) for sign-in and account management, and user-generated content (space and list names, Shopping items, quantities and notes) for app functionality. Include membership, invitation and archive records, personal cart order, and verify what diagnostics and support actually receive. Check which Google claims are received, used, sent off-device or retained, including any email or display name, rather than inferring collection from the presence of Google sign-in. Review user-initiated sharing (including Android's invitation share sheet), transfers to Google and Azure, and whether any Play sharing exception applies. Verify purposes, required vs. optional collection, in-transit encryption, retention and deletion; do not claim “no data collected” or count all processor transfers as Play-defined sharing. Closed/open testing and production require the form; internal-testing-only is exempt under current guidance. Keep the [public privacy notice](https://hibi.calcifer.tech/privacy), the in-app link and the form consistent with the shipped release.
- **Review access:** If private admission is enabled, a Google account alone cannot reach protected features. Before review, approve and verify a dedicated, admitted review identity with synthetic spaces and Shopping data. Supply English instructions and reusable access to all gated features in Play Console's App access only after authorization. Test the actual review build from a clean device without owner intervention, location restrictions, one-time invitations, or personal MFA. If Google sign-in cannot meet [review sign-in requirements](https://support.google.com/googleplay/android-developer/answer/15748846), stop and agree on a compliant path; do not expose owner credentials or add an authentication bypass.
- **Deletion:** Google Play requires data-deletion answers. The first Google sign-in can create a Hibi account even with no separate sign-up button; treat that as account creation for the [account deletion requirement](https://support.google.com/googleplay/android-developer/answer/13327111). Provide a readily discoverable in-app path to initiate deletion and an accessible public web request path naming Hibi or Calcifer Studio that works without reinstalling or opening the app. Sign-out, revocation, deactivation and an unverified support address are not substitutes for deleting the account and associated data. Decide and test identity verification, session revocation, deletion of identity and personal data, treatment of shared records and archives, justified retained data and retention periods, and preventing restored backups from reviving deleted data. Make the request path and any permitted retention clear in the notice and form only after the workflow is verified. This change does not implement deletion.
- **Signing and test tracks:** Separately approve the first AAB, [Play App Signing](https://support.google.com/googleplay/android-developer/answer/9842756), and a test-track plan. Decide whether the Play-delivered app uses the owner signing key or a different app signing key, and keep the upload key distinct. A different delivered signer prevents an in-place update of the existing owner APK with the same application ID. Use the delivered app signing certificate (not the upload certificate) for the Android OAuth SHA-1 and any applicable Digital Asset Links SHA-256; verify sign-in, links and update behavior with the Play-delivered build before widening access. Decide between [internal and closed testing](https://support.google.com/googleplay/android-developer/answer/9845334) and verify the developer account's eligibility. For qualifying new personal developer accounts, [production access requires a closed test](https://support.google.com/googleplay/android-developer/answer/14151465) with at least 12 testers opted in continuously for 14 days; internal testing does not substitute for it. Do not enroll, upload, invite testers or publish under the owner APK approval.

### Keep the privacy notice aligned with the release

The notice describes Google-only sign-in. Coordinate any future notice update with the Android, backend and public-site rollout. The notice explains that Google handles account selection, Hibi verifies a sign-in assertion and associates the verified Google issuer and subject with an internal Hibi account (not by email), and Hibi issues its own session. Check the actual assertion/profile fields and retention, the absence of Google service permissions or Google refresh tokens, and Hibi's encrypted on-device refresh storage, server credential digests and real expiry/revocation behavior before describing them. Keep the existing shared-data, archive, hosting, backups and support disclosures unless those practices change. Verify diagnostics contents and retention with the operator before adding specifics. Do not advertise account deletion until there is a tested request and deletion workflow.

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

### Google session integration

Run `./gradlew --offline :app:verifyGoogleIntegration -PhibiIntegrationSerials=emulator-5554,emulator-5562` on the pinned disposable AVDs. The task uses the real Rust API with an ephemeral signing key and a disposable PostgreSQL database, plus the real Android session client and encrypted Keystore storage. It replaces the Google chooser with synthetic assertions; it does not call Google or require an OAuth profile. The fixture CA is trusted only by the instrumentation process. Its report under `app/build/reports/hibi-google-integration/` contains phase results and allowlisted HTTP status codes, not session credentials. This suite does not replace testing the real chooser on the owner device.

## Migration from the prototype commands

The prototype APK variants and scripts below are retired. Gradle no longer uses the old `verification/` directory.

| Prototype command | Gradle replacement |
| --- | --- |
| `assembleDebug` or `assembleFixture` | `:app:assembleIntegration` |
| `assemblePhoneTest` | `:app:assembleSignedRelease` (owner signing required) |
| `verification/authenticated.py` | `:app:verifyIntegration` |
| `verification/run.sh` | `:app:verifyWidget`, `:app:captureWidgetReferences`, `:app:verifyWidgetUpdate` |
