# Tasks

## 1. Consolidate APK variants without migrating identities

- [x] 1.1 Move `phoneTest` production endpoint and verified App Link configuration into `release`. Build and inspect its merged manifest, application ID, non-debuggable status, and exclusion of test-only resources against the prior owner APK contract.
- [x] 1.2 Generate the new release signing key and track only a SOPS + Age encrypted keystore and unlock inputs for explicitly approved recipients. Verify recovery and that absent or invalid inputs fail without debug signing. Build and verify a non-debuggable APK with the same package and HTTPS callback URL, a version code above the owner-only v3 build, and the new certificate fingerprint. Record the public fingerprint for a separately approved App Link rollout and fresh install; do not install, publish, or push as part of this task.
- [x] 1.3 Add `integration` source sets and Android test wiring with the same isolated APK ID and callback scheme as `fixture`. Build and inspect its APK and instrumentation APK; confirm fixture trust and callback configuration are absent from `release`.
- [x] 1.4 Make the built-in Hibi preview the normal `design` launcher. Update the launcher icon test and verify on an offline emulator that Soglia opens interactive sample spaces and Shopping without a browser, certificate setup, or server.

## 2. Migrate real-service integration to Gradle

- [x] 2.1 Add host-side Kotlin build logic and test the explicit AVD selection and preflight checks, including rejection of a wrong profile or target before any device mutation.
- [x] 2.2 Implement the Gradle Build Service for disposable Redis, PostgreSQL, Rust issuer, and Rust API instances plus scoped test TLS and ADB forwarding. Test readiness, bounded startup, and cleanup on normal exit, partial startup failure, and an instrumentation failure; confirm logs and evidence use only allowed non-sensitive fields.
- [x] 2.3 Add the Gradle integration entry point and migrate the real browser → callback → code exchange → protected spaces slice. Pass it on the prepared Android 16 and 17 emulators and verify both the Android result and the independent service-side observations.
- [x] 2.4 Port the denied-user, process-restart restoration, concurrent and rejected renewal, credential rotation, and shared-space checks, plus existing Hibi API routing assertions. Run the full real-service matrix on both profiles; test that a failed, missing, or skipped required scenario cannot produce a passing report.

## 3. Migrate offline, widget, visual, and update checks

- [x] 3.1 Replace the prototype activity assertion with Hibi's signed-out screen. Port offline install, launcher widget add/display/tap, and separate app/widget outcomes to Gradle; pass without starting backend services on Android 16 and 17.
- [x] 3.2 Add Gradle visual verification and explicit capture entry points. Port the host image comparison, prove it fails with a useful diff on a changed image, capture and review Hibi and widget baselines on both profiles, store the reviewed PNGs outside `verification/`, and pass comparison without replacing references.
- [x] 3.3 Port the in-place widget update check using two separately retained integration APK versions with the same app ID and test signer. Verify the version increases, the widget ID is unchanged, the widget redraws, and tapping it opens Hibi on both profiles.

## 4. Retire legacy entry points after parity

- [x] 4.1 Update the Android README and any active build consumers with the three variants, Gradle commands, host prerequisites, emulator guardrails, signing directions, evidence locations, and migration from old commands. Check that any remaining old-path references are historical or describe the migration.
- [x] 4.2 Once both Android verification suites pass and images are migrated, retire the `debug`, `phoneTest`, and `fixture` APK variants and remove `app/hibi-android/verification/`. Verify from a clean build that only the three intended variants remain and both Gradle workflows run without the legacy directory; retain the signed-release metadata check as a separate gate.
