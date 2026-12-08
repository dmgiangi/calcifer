# Hibi Android demo

This standalone project contains the offline `Hello World` activity and home-screen widget. It has no backend or Internet permission. `io.calcifer.hibi.demo` is only a demo ID; choose the final application ID before any Play upload. Do not use debug signing for distribution.

## Build and inspect

Use a JDK compatible with Gradle 9.4.1 (verified using Temurin 25.0.2; AGP requires at least 17). Set explicit paths in the calling shell or CI environment; neither Android Studio nor an interactive shell startup is required. The project pins Gradle 9.4.1 with its distribution checksum, AGP 9.2.1, built-in Kotlin / Compose compiler 2.2.10, Compose BOM 2026.02.01, and Glance 1.1.1. The Compose test uses Espresso 3.7.0 because the older transitive release calls an InputManager method unavailable on Android 17.

```sh
export JAVA_HOME=/absolute/path/to/jdk
export ANDROID_HOME=/absolute/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" 'platforms;android-37.0' 'build-tools;36.0.0' 'platform-tools'
./gradlew assembleDebug
```

Run from `app/hibi-android/`. Accept applicable SDK licenses using `sdkmanager --licenses` if needed. The output is `app/build/outputs/apk/debug/app-debug.apk` (code 1 by default). Check the demo ID, `application-label:'Hibi'`, `application-debuggable`, minimum API 36, compile/target API 37, and the `Android Debug` signer:

```sh
apk=app/build/outputs/apk/debug/app-debug.apk
"$ANDROID_HOME/build-tools/36.0.0/aapt" dump badging "$apk"
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --print-certs "$apk"
```

## Explicit-target install, update, and removal

Use `adb devices -l` to identify the intended emulator or one owner-authorized phone. Set `serial` to that exact serial before issuing commands; do not use an implicit device. On a fresh device:

```sh
serial=emulator-5560   # Substitute the selected device's serial.
adb -s "$serial" install "$apk"
adb -s "$serial" shell am start -n io.calcifer.hibi.demo/.MainActivity
```

Long-press unused Home space, choose **Widgets**, find **Hibi**, and add its widget. It should show **Hello World** and open Hibi when tapped. Rebuild with `./gradlew -PhibiVersionCode=2 assembleDebug` (or a higher code than is installed) and use `adb -s "$serial" install -r "$apk"` to update without removing the existing widget. Reuse the original application ID and signing certificate. Running `./gradlew assembleDebug` afterward restores the default version-code-1 build but cannot downgrade an installed version 2.

For `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, compare `apksigner verify --print-certs` on the new APK and the original or installed base APK (`adb -s "$serial" shell pm path io.calcifer.hibi.demo`, then pull the returned `base.apk` path). Different hosts usually have different debug keys. Use the original signer; do not silently uninstall. `INSTALL_FAILED_VERSION_DOWNGRADE` instead means the installed version code is higher. If the tester opts to discard the demo, remove its widget via the launcher and run `adb -s "$serial" uninstall io.calcifer.hibi.demo`. Uninstall removes the app and its local data, and also removes any remaining Hibi widget instances.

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

## Terminal verification

```sh
./verification/run.sh emulator-5560 verify
./verification/run.sh emulator-5562 verify
./verification/run.sh emulator-5560 update
./gradlew lintDebug
```

Run the commands sequentially from this project root because they share APK build outputs. `verify` and `capture` are destructive **only on the selected, checked dedicated AVD**: they set offline/light mode, lock portrait orientation, disable UI animations for stable capture, remove the Hibi app and test package if present, and reset Pixel Launcher's local data to get an empty workspace. Both modes then clean-install code 1. Compose asserts visible `Hello World` and the resolved launcher activity's `Hibi` label. UI Automator finds Hibi through the picker, adds it, checks visible widget text, taps the widget, and checks that `Hello World` appears in the foreground Hibi activity. `update` uses the already placed widget without clearing anything, verifies the installed and replacement APKs have the same certificate, confirms the version increases and the widget ID is unchanged, then taps it again.

Each run prints its report directory under `build/verification/hibi-apiNN/`. A `verify` run records the profile and offline settings, raw instrumentation reports, actual PNGs, and visual comparison output (including a pink-highlighted PNG diff on mismatch). If an instrumented test fails, the runner also attempts to save the full emulator screen immediately afterward for local diagnosis. Use disposable AVDs with no signed-in accounts; check failure screenshots before sharing. The app capture is a fixed center crop, and the widget capture records the inside of the widget card, excluding its rounded corners and Home wallpaper. Neither crop includes the clock, status bar, or accounts. References are per profile under `verification/references/`. To propose new references, run `capture` in place of `verify`, review both PNGs for content and cropping, then copy them explicitly. Do not treat a capture-only run as a visual pass. To exercise a negative check without editing the bitmaps in source control, change a copy of a captured PNG and run:

```sh
"$JAVA_HOME/bin/java" -Djava.awt.headless=true verification/CompareImages.java reference.png changed.png diff.png
```

Expect exit status 1 and a readable `diff.png`. No Android Studio UI or MCP is needed.

## Recorded verification

The independent verification rerun built and inspected version 1. The APK was debug-signed (`CN=Android Debug`, verified APK Signature Scheme v2), was debuggable, had no `INTERNET` permission, and reported `io.calcifer.hibi.demo`, minimum API 36, and compile and target API 37. `assembleDebug`, `assembleDebugAndroidTest`, and `lintDebug` passed. Lint reported eight warnings (dependency versions and manifest metadata), with no errors.

| AVD | Run | Functional result | Visual result |
| --- | --- | --- | --- |
| Android 16 (API 36) | `build/verification/hibi-api36/verify.2ll9Gm/` | Clean install offline; launcher label and Compose UI passed; picker add, widget text and tap passed | App 810×640 and widget 304×157 exactly matched reviewed references |
| Android 17 (API 37) | `build/verification/hibi-api37/verify.4xXOZT/` | Clean install offline; launcher label and Compose UI passed; picker add, widget text and tap passed | App 810×640 and widget 407×133 exactly matched reviewed references |

API 36 in-place update: `build/verification/hibi-api36/update.O8LUhu/`. The installed APK and its version-2 replacement had the same certificate. The widget ID was unchanged, and tapping the existing widget opened the updated activity. The receiver refreshes existing Glance widgets on package replacement; the test waits for the refresh so starting instrumentation does not interrupt it. The Android 17 picker required selecting the center of the identified widget-details row because UI Automator 2.3 could not consistently select its virtual Add button directly.

Negative visual check: `build/verification/negative.M6frYu/`. A visible rectangle painted over a copy of the API 37 widget capture changed 1,230 pixels. The comparator exited 1 and produced a readable `diff.png` highlighting exactly that rectangle. The four reviewed reference PNGs are in `verification/references/`; all report paths above are generated locally and ignored by Git.

## Owner-operated Android 16 phone check

**Passed separately from the emulator checks.** The owner used a Samsung SM-A546B running Android 16 (API 36) with One UI Home (`com.sec.android.app.launcher`). The version-1 debug prototype was installed via USB ADB; the installed APK matched the preserved prototype by SHA-256. The owner confirmed that Hibi was available in the widget picker, showed `Hello World` on the Home screen and opened the Hibi activity showing `Hello World` when tapped. No Android 17 physical phone is required.

For repeat runs, follow the explicit install and widget steps above on an owner-authorized phone only. If device policy blocks installation, record the blocker without changing security settings. Do not capture an account, credentials, or a personal desktop.

## Appearance

Open **Account → Theme** to switch between **Terra** (default) and **Forest**. The change applies immediately to Hibi's native screens, follows Android's light or dark mode, and is saved only on that app installation. It is not synced to the Hibi account and does not recolor the launcher widget.

## Interactive design build

**Hibi UI Preview** is a second launcher entry in the `design` APK for visual checks on an authorized phone. It opens Shopping with two sample spaces and in-memory carts. No sign-in, server, certificate, browser setup, or USB forwarding is required. Edits are lost when the preview closes. Invitation creation and sharing are not supported. It shares the Design APK, not the signed owner app's package or data.

In Android Studio, choose the **design** build variant of `app`. It installs as **Hibi Design** (`io.calcifer.hibi.demo.design`) alongside the other builds, and uses the same Compose UI, login flow, and Rust API. It is debuggable for Live Edit and only points to the local test services at `https://localhost:18443`.

1. Boot a dedicated `hibi-api36` or `hibi-api37` AVD with the pinned image described above. Enable airplane mode and turn Wi-Fi off. Use `adb devices` to identify its exact serial; use an AVD without any existing user CA trust.
2. From `app/hibi-android/`, run `python3 verification/authenticated.py --design --serial emulator-5554`, substituting the actual serial. Add `--skip-build` if both local Rust binaries are already built and current. Enter a temporary, local-only password when prompted; do not reuse a real password.
3. Keep that terminal open. In Android Studio, select the same AVD and press **Run**. Sign in as `member` with the password you chose. Use Live Edit for UI iterations.

The command starts a disposable issuer, API, Redis, and PostgreSQL. It connects the selected AVD with `adb reverse`, adds a temporary local CA, and restarts Chrome so it can read that CA. It does not install or uninstall apps or clear app or browser data. Test spaces and their shopping carts survive subsequent Android Studio runs while the terminal session stays open. Press **Ctrl+C** to remove the test connectivity and stop the services; the temporary database is discarded. Do not run the acceptance suite alongside a design session: both use the same local port.

With an active space, open **Shopping** and use the lower-right **Actions** wheel to create a cart or add an item. The list expands one cart at a time without leaving Shopping. Long-press a cart or item for removal options; confirm explicitly before deleting an entire cart. The bottom-center **Sections** wheel changes sections independently.

For a future rollout, the Shopping APK requires the migrated backend and explicit ingress routes for Shopping. The local design gateway handles those routes without changing any cluster configuration.

## Authenticated session integration

Run `python3 verification/authenticated.py` from this directory to build and test the real browser flow on **both** pinned disposable AVDs above. Use `--serial emulator-5560` or `--serial emulator-5562` for one OS, and `--skip-build` only to reuse known fixture build outputs. Both emulators must be booted in airplane mode with Wi-Fi off; the harness refuses other targets. It installs only the fixture packages, temporarily trusts a disposable CA, and clears Chrome and fixture app data on the selected disposable emulators. Do not use an emulator containing valuable data or a physical device.

The suite uses local Rust issuer and API binaries, pinned Redis and PostgreSQL images already cached in local Docker, and disposable login inputs and signing keys. A fresh PostgreSQL database is used for each emulator profile. The harness does not pull these images or use production. Python 3, OpenSSL, `htpasswd`, local Docker, ADB, and the offline Gradle and Cargo toolchains are required. Use Temurin 25.0.2 for Gradle; GraalCE 25.0.2 failed the Android SDK `jlink` transform in local rehearsal. The scenarios cover interactive approval, creating a protected space from an empty membership list, and denial for a non-member without any protected API calls. They verify that the created space reappears after process death, both concurrent membership reads succeed after token expiry with one refresh, and a real issuer rejection returns to sign-in. They also cover sharing spaces between eligible accounts, switching the active space, and leaving as the last member. Evidence under `build/hibi-authenticated/` contains pass/fail, allowlisted API route names and statuses, safe counts, and Hibi-only sign-in result screenshots. It does not include browser logs, credentials, invite codes, or token data.

For compatibility rehearsals, `--code-only` uses the old catalog shape and runs only interactive sign-in and protected space access; `--sign-in-only` skips renewal and shared spaces without changing the catalog. Use `--issuer-binary` or `--apk-dir` with `--skip-build` to select locally built artifacts. The fixture APK and its test APK must support the space-based proof; older timestamp-only test APKs are not compatible.
