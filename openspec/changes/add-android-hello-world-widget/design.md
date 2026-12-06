# Design

## Context

See `proposal.md` for scope. The development PC has both SDK platforms, an Android 16 virtual device, and working KVM; it still needs an Android 17 system image and virtual device. The application and the launcher are separate UI surfaces, so an in-app test cannot prove that the home-screen widget works.

## Goals / Non-Goals

**Goals:** One terminal-driven path from source to APK, from APK to a known target, and from an installed widget to repeatable test evidence. Separate developer installation from the household's eventual update channel.

**Non-Goals:** A release pipeline, a store account, an Android client/server integration, or an MCP dependency for repeatable tests.

## Decisions

### Keep the first slice local and native

Use a top-level `app/` directory with two sibling project roots: `app/hibi-android/` for the Hibi Android client and `app/hibi-backend/` for the future Rust service. Only the Android project is created in this change. A Rust HTTP service would add network, deployment, and error cases unrelated to proving installation and is deferred.

Start a standalone Gradle project under `app/hibi-android/` with a Gradle Wrapper, Kotlin and Jetpack Compose for the activity, and Jetpack Glance for a static AppWidget. Use API 36 as the minimum and compile and target API 37. Pin compatible toolchain versions and document terminal setup without relying on Android Studio settings or a developer-specific SDK path. Provide a launcher activity and discoverable widget; tapping the widget opens that activity. Use the launcher's widget picker for the first iteration rather than requiring a separate in-app pinning flow. Define `Hibi` once as the Android `app_name` string resource for the launcher label. Keep `Hello World` as the sample text in the activity and widget. Keep the display name separate from the package and application ID. Choose the final Google Play application ID before the first Play upload.

### Use a debug APK for the development loop

Build with the Gradle Wrapper and keep the debug APK as a test artifact. Install onto a selected running emulator or an owner-authorized device via [`adb`](https://developer.android.com/tools/adb), with an explicit device selector when issuing install or update commands. Use a dedicated demo application ID. Exercise in-place replacement on a test emulator with the same application ID and signing certificate and an increased version code; confirm the placed widget still works. A locally generated debug certificate is sufficient on a single host, but debug artifacts from different hosts are not assumed to have matching signatures. Do not silently uninstall on a signature mismatch.

Record the install/update procedure and explain how to remove the demo and its widget. For the manual smoke test, select one owner-authorized physical phone running Android 16, verify its OS version, install the debug APK with `adb`, add the widget using its normal launcher, visually verify `Hello World`, and tap it to open the app. Record the phone model, OS version, launcher, and result. If no eligible phone is available or a policy such as [Samsung Auto Blocker](https://www.samsung.com/us/support/answer/ANS10003636/) prevents installation, record the blocker and leave this check pending; never change a phone's security settings automatically.

Google Play Internal testing is the chosen follow-up for household distribution. Validate standard Play Store updates there using two successive builds; do not create or store a release key or configure Play Console in this change.

### Use instrumented tests and screenshots as separate evidence

Keep the application UI assertion in a Compose test and use UI Automator to verify the launcher flow externally: add the widget via the picker, assert the displayed text, tap it, and assert that the activity opens. Run the same flow on documented, dedicated Android 16 and 17 AVD profiles with a fixed launcher, locale, theme, and screen size. Start from a known state and never reset a personal device. Capture app and widget images and expose the functional report and image differences on failure. Use references per AVD profile, comparing the app content and the widget region rather than unstable parts of the Home screen such as the clock and wallpaper. Initial visual references are reviewed before acceptance. No Android Studio or MCP is required to run the verification once the SDK and AVDs are prepared.

## Risks / Trade-offs

- A reference emulator does not reproduce a household phone's launcher → the manual Android 16 run validates the selected phone and launcher only; do not infer coverage of the other phone or a physical Android 17 device.
- Launcher workflows differ by image and can become flaky → pin the test profiles, prefer supported semantic selectors and condition-based waits, and retain screenshots and logs on failure.
- An install succeeded on one phone does not establish a repeatable update channel → record install constraints, and separate disposable debug builds from future distribution and signing decisions.
