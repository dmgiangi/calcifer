# Tasks

## 1. Android Setup

- [x] 1.1 Define the supported JDK, SDK and AVD profiles, including the API 37 system image. Verify from a terminal that both AVDs boot and report the expected Android API levels; document prerequisites without relying on interactive shell startup.
- [x] 1.2 Scaffold the standalone Kotlin project under `app/hibi-android/` and pin the Gradle Wrapper and compatible Android dependencies. From that project root, verify `./gradlew assembleDebug` produces a debug-signed APK with the expected demo application ID and SDK levels. Leave `app/hibi-backend/` uncreated until the Rust service change.

## 2. App and Home-Screen Widget

- [x] 2.1 Define `Hibi` in the Android `app_name` resource and verify the launcher uses it as the label. Add the Compose activity and a functional test that verifies it displays `Hello World` without requiring network access.
- [x] 2.2 Add the Glance AppWidget with `Hello World` and make it open the sample activity. Verify the widget is selectable in the system launcher picker and the tap reaches the activity.

## 3. Installation and Updates

- [x] 3.1 Document APK output, explicit ADB target selection, first install, in-place update, signature mismatch diagnosis, and opt-in removal. Exercise clean install and launch on the reference emulators, and a same-signer higher-version update on an emulator with the widget still placed.
- [x] 3.2 Run the manual smoke test on one owner-authorized physical Android 16 phone: verify the OS version, install via `adb`, add the widget from the launcher, verify `Hello World`, and tap to open the app. Record model, OS version, launcher, and outcome. If the phone is unavailable or installation is blocked, record the blocker and leave this task open. No physical Android 17 phone is required.

  Passed on the owner's Samsung SM-A546B, Android 16 (API 36), One UI Home (`com.sec.android.app.launcher`). Installed the standalone debug prototype via USB ADB and verified that the installed APK matched the preserved version-1 APK by SHA-256. The owner confirmed that Hibi could be added from the widget picker, displayed `Hello World`, and opened the Hibi activity showing `Hello World` when tapped.

## 4. Autonomous Verification

- [x] 4.1 Add the UI Automator launcher scenario and a documented terminal entry point for both Android versions. Verify reported assertions cover adding the widget, seeing its text, and opening the activity from it without Android Studio or MCP.
- [x] 4.2 Add app and widget screenshots and reviewed reference images for each pinned AVD profile. Verify an unchanged run passes and a deliberate visible mismatch produces a failing check and a usable image diff.
- [x] 4.3 Run the full terminal workflow on the Android 16 and 17 emulators. Record functional reports and visual results for each API level separately from the manual phone result in task 3.2.
