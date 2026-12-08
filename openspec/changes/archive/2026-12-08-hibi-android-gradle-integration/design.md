# Design

## Context

`app/build.gradle.kts` currently defines both built-in Android build types and custom `phoneTest`, `fixture`, and `design` variants. The authenticated runner in `verification/authenticated.py` prepares real services and a guarded ADB target; `verification/run.sh` owns separate offline install, widget, image comparison, and update checks using the prototype debug APK. `Hibi UI Preview` already uses Hibi's live Compose screens with an in-memory transport. The current owner APK is distributed separately from the preview.

This change consumes the protected-spaces acceptance path already used by the app and described in `hibi-section-navigation`. It does not reintroduce Diagnostics or `/api/v1/time` in Android, change the issuer/API contracts, or rewrite the in-flight authentication and shared-shopping specs.

## Goals / Non-Goals

**Goals:** Make Gradle the single entry point for Android builds and verification, keep process ownership on the host, and retain equivalent real-service, offline widget, visual, and update coverage.

**Non-Goals:** No new backend implementation, services in an APK, account or package migration, widget redesign, or production rollout. The sole owner-only APK needs a one-time signing-key replacement, not an Android signing-lineage migration. No requirement to replace Android SDK commands or real service binaries with Kotlin implementations; only the orchestration moves to Gradle/Kotlin.

## Decisions

### Use the existing APK identities with the new variant names

- Apply `phoneTest` endpoint and HTTPS App Link configuration to `release` and preserve `io.calcifer.hibi.demo.phone`. Generate a new dedicated signing key once, before broader distribution, and version only the SOPS + Age encrypted keystore and any encrypted unlock inputs. Approve recipients explicitly; do not grant a cluster or CI access to release signing by default. Authorized signing may use restricted temporary files outside the repository or an approved signing environment. Check that the envelope can be recovered by the approved operator before treating it as the release baseline.
- Make the distribution task reject missing or invalid inputs and verify the resulting package, expected new certificate, version code, signed status, and non-debuggable manifest. The first new-key APK must have a higher version code than v3 and requires an owner-approved reinstall; that reinstall loses local Android app data but does not delete server-side Hibi state. Future updates use the new key in place. An unsigned inspection artifact is not a deliverable.
- Rename the integration source sets and variant hooks, retaining `io.calcifer.hibi.demo.fixture` and the existing isolated callback scheme. Make `integration` the default Android instrumentation target and keep design-specific checks available when selecting `design`. Use Android Components variant filtering to stop publishing `debug`; it can remain a configuration template if needed by AGP. Renaming the package as well would make migration larger and unnecessary.
- Make the existing standalone preview the normal `design` launcher entry. Reuse its in-memory transport, initial spaces/carts, and adaptive Soglia icon. Remove the design-only real-services launcher route and its trust configuration; do not add a mock HTTP service for this purpose.

### Use a host-side Gradle Build Service for real integration

- Put the lifecycle implementation and its JVM tests in an included Gradle build (`build-logic`) inside `app/hibi-android/`, not in application sources or in one large module build script. A Kotlin Gradle task such as `:app:verifyIntegration` consumes the built integration APK and test APK and runs Android instrumentation on explicitly selected emulator profiles.
- Check tooling, disposable AVD identity, and expected emulator setup before modifications. Use per-run or per-emulator temporary configuration, identities, databases, and keys. Prepare Redis and PostgreSQL, then the actual Rust issuer and Hibi API, and bootstrap the existing isolated browser/TLS and endpoint-routing behavior. Bind host services locally, wait for readiness with deadlines, and collect only safe counters, results, and cropped app evidence. Use the backend's existing build inputs rather than routing integration to a live cluster.
- Let an `AutoCloseable` Build Service own processes, temporary trust, forwarding, and teardown. Use explicit cleanup on partial-start and instrumentation failures as well as normal service close. Keep service state across Hibi process restarts. Do not consider an `am instrument` success exit code sufficient; validate reported verdicts and the independent service observations. Pass credentials only through restricted inputs, not command-line arguments, Gradle output, or retained reports.
- Keep emulator-mutating tasks uncached and prevent concurrent runs from sharing the same device or host resources. A Gradle/JVM task or Build Service provides a managed lifecycle; test-APK bootstrap and background `Exec` without ownership were rejected because they couple services to app restarts or leave cleanup ambiguous.

### Keep offline widget verification independent of real services

- Add Gradle entry points for offline widget verification, intentional reference capture, and an in-place update check. Reuse the signed integration variant on a dedicated, clean test AVD; no fixture services, production endpoints, or owner signing key are used. Arrange older and newer test APKs with the same identity and signer and separate output paths, rather than rewriting one APK while the check is using it.
- Update the prototype activity assertion to Hibi's signed-out surface. Keep widget discovery, visible content, tap behavior, package-replacement re-render, and stable widget-ID checks. Migrate the image comparator to host-side verification and keep PNG baselines as test resources outside `verification/`; capture current app references on both emulator profiles and retain or refresh the widget references as visual review dictates. The verify task only compares; reference capture never counts as a pass and must not implicitly accept a new image.

## Risks / Trade-offs

- **APK update or redirect breaks** → Verify the first release has the unchanged package and App Link URL and the intentionally changed approved certificate before delivery. A later rollout must update the Cloud public Digital Asset Links statement with the new fingerprint and verify it before accepting the fresh install. Do not use an owner key for automated widget checks.
- **False green with a skipped test or mocked response** → Require explicit expected scenario results and service-side observations in both supported emulator profiles; keep any optional instrumentation filters out of acceptance claims.
- **Leftover processes or emulator state** → Close only resources created by the run, with bounded teardown and tests for failed setup and failed assertions. If the host is forcibly terminated, document how to identify and clean up its owned resources before retrying.
- **Visual drift or accidental data capture** → Use validated device profiles, bounded screenshots of synthetic app/widget content, separate reference updates, and a negative comparator test.

## Migration Plan

1. Add `release` and `integration` equivalents while retaining the legacy workflows during migration. Verify the new identities and App Link contract before retiring old Gradle tasks. Move the standalone preview to the regular `design` launch path.
2. Port the real-service happy path first: browser → callback → protected space. Then migrate denied access, refresh coordination and failure, and shared-space checks on both Android versions. Preserve test safeguards and recovery behavior, not the old script implementation.
3. Port offline verification and update behavior, validate new visual references, and update active docs and any build consumers. Recover the encrypted signing material as an authorized recipient and confirm signed release metadata under the new key. Publishing the public fingerprint, removing the old app, installing the replacement, and production smoke remain separate approved operations.
4. Remove `app/hibi-android/verification/` and the retired variant definitions only after the replacement commands pass and do not reference the directory. Preserve historical OpenSpec evidence as historical records. Reverting the change restores the old tools; it does not require an app data migration or a change to the deployed package identity.
