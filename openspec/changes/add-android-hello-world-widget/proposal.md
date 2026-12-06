# Proposal

## Why

Before building Hibi and its Rust backend, verify that we can build and install a native Android app, place a real widget on the home screen, and check both surfaces from an agent-run test. Also confirm that the debug APK and widget work on a real launcher, independently of Play distribution.

## What Changes

- Add a small Android-only Kotlin app with a Jetpack Compose screen and a Jetpack Glance home-screen widget, both showing `Hello World` without network access. Tapping the widget opens the app.
- Produce a debug APK from the command line and document the first-install and in-place-update flow for an emulator and an explicitly authorized phone.
- Add command-line checks with functional assertions and screenshots on Android 16 and 17 emulators. Separately, run a manual installation and widget smoke test on one owner-authorized physical Android 16 phone. A physical Android 17 phone and testing both household phones are not required.
- Defer Google Play Internal testing and verification of standard Play Store updates to a later change. This change does not publish an app or set up distribution accounts.
- Defer the Rust service, API, application data, authentication, and cluster deployment. This first iteration is deliberately local and static so it isolates Android packaging, installation, and launcher behavior.

## Capabilities

### New Capabilities

- `android-hello-world-widget`: Installable native Android proof of concept with a home-screen widget and repeatable verification.

### Modified Capabilities

None.

## Impact

New standalone Hibi Android project under `app/hibi-android/`, Android SDK and Gradle Wrapper requirements, instrumented tests, and an installation runbook. Reserve `app/hibi-backend/` for the later Rust service without creating a placeholder backend in this change. No changes to either cluster or existing backend services. No signing keys or credentials are committed.
