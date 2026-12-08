# Proposal

## Why

Hibi's Android build types still reflect the original prototype, and full verification is split across Python, Bash, and Gradle. Give developers three clearly scoped variants and one Gradle entry point for each verification workflow without replacing real-service integration with mocks. Before broader distribution, replace the signing key once with the owner's approval; only the owner's existing build requires a reinstall.

## What Changes

- Consolidate installable variants to `release`, `integration`, and `design`. `release` replaces `phoneTest` and preserves the existing owner APK's application ID, HTTPS callback URL, and production endpoints. `integration` replaces `fixture`; it keeps the existing isolated package and callback identity. `design` is a standalone, in-memory preview with the existing Soglia launcher icon and no local services.
- Replace the owner-only APK signing key once. Track the new keystore only as SOPS + Age ciphertext for explicitly approved recipients; the new certificate becomes the baseline for future in-place updates. Prepare the public fingerprint for a separately approved App Link rollout and fresh install.
- Move real-service integration setup and teardown into Gradle/Kotlin on the development or CI host. Keep the isolated Android 16 and 17 browser, issuer, API, and data-service checks; do not bundle server processes inside an APK.
- Replace the old offline sample verification with Gradle-driven installation, widget, in-place update, and visual checks for Hibi. Retain the widget's offline launcher behavior and use current Hibi visual references rather than the old sample activity reference.
- **BREAKING (developer workflow):** retire `debug`, `fixture`, and `phoneTest` as APK variants and remove `app/hibi-android/verification/` only after the replacement checks, resources, and documentation are in place.

## Capabilities

### New Capabilities

- `hibi-android-build-and-verification`: The supported Android variants and Gradle-managed real-service verification, isolated from production and from the offline design workflow.

### Modified Capabilities

- `android-hello-world-widget`: Replace the obsolete offline sample APK and activity expectations while preserving offline widget behavior, functional and visual checks, in-place update coverage, and separate physical-device acceptance.

## Impact

- `app/hibi-android/`: Gradle variant configuration, manifests, signing input contract, source sets, tests, visual references, and developer documentation.
- Local developer machines and CI still need the Android SDK and the supported real service tooling; Gradle owns their test lifecycle. Remove the bespoke Python and Bash entry points instead of adding new ones.
- Existing Hibi authentication, shared spaces, shopping behavior, and package names remain unchanged. A later rollout must coordinate the public App Link certificate update and the owner's reinstall. Publishing that change, removing the installed app, and testing on the owner's phone require separate approval.
