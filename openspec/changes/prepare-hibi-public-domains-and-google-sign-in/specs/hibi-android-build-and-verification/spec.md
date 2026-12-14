# Spec Delta

## MODIFIED Requirements

### Requirement: Hibi produces three isolated Android variants

Hibi SHALL expose only `release`, `integration`, and `design` as installable application variants. Their application IDs SHALL remain `io.calcifer.hibi.demo.phone`, `io.calcifer.hibi.demo.fixture`, and `io.calcifer.hibi.demo.design`, respectively. `release` SHALL use normal TLS, the canonical API origin, and production Google sign-in, without fixture state, test trust, preview or orchestration. The documented distribution build SHALL fail clearly if required signing inputs, production endpoints or the configured Google client ID are absent and SHALL NOT substitute a debug signer. The retired Calcifer sign-in callback SHALL NOT be registered by the new release.

#### Scenario: Gradle exposes only the supported APK variants
- **WHEN** a developer inspects the installable variants in a clean checkout
- **THEN** only `release`, `integration`, and `design` are available with their documented application IDs

### Requirement: Hibi establishes a new release signing identity before broader distribution

Hibi SHALL retain the established owner release signing certificate as its baseline. The repository SHALL track only the SOPS + Age ciphertext for the owner keystore and stored unlock credentials, encrypted to approved recipients. Plaintext signing material SHALL NOT be tracked, logged or packaged. The release check SHALL verify the non-debuggable package and public signing fingerprint. The website's Digital Asset Links document SHALL remain separate from the Google sign-in flow and SHALL name only approved signing certificates. Production association changes or device updates SHALL require separate approval.

#### Scenario: The first release under the new key requires a fresh install
- **WHEN** the first APK signed with the established release key is compared with the earlier owner-only v3 build
- **THEN** its signing certificate is different and in-place update from v3 is not supported. This historical migration does not authorize a new signing key or fresh install for this change.

#### Scenario: Later releases can update the app in place
- **WHEN** the new owner APK uses the baseline certificate, the same package and a higher version code
- **THEN** it is eligible for in-place update without clearing application data or removing the widget
- **AND** the public association on `hibi.calcifer.tech` matches the installed package and signing certificate without depending on the retired Calcifer callback

## ADDED Requirements

### Requirement: Gradle verifies Hibi sessions against disposable state

The project SHALL provide a documented Gradle entry point to start isolated Hibi API and PostgreSQL fixtures with disposable identities, signing material and test TLS. Automated Android tests SHALL use a fixture credential adapter with synthetic assertions while keeping the Android Hibi session client and Hibi API real. The harness SHALL require explicitly selected disposable Android 16 and 17 emulators before device mutation and SHALL NOT use real Google accounts, production endpoints, keys, credentials or state. The workflow SHALL NOT require bespoke scripts or manually started services.

#### Scenario: Integration verifies sign-in and protected Hibi behavior
- **WHEN** the Gradle check runs on the designated Android 16 and 17 emulators
- **THEN** it proves the app can establish a Hibi session, load protected spaces, exercise shared Shopping, and deny an ineligible identity
- **AND** it proves silent restoration, one refresh for concurrent callers, credential rotation and interactive recovery after rejected renewal

#### Scenario: Host services survive an app restart
- **WHEN** Hibi is stopped and relaunched during a test scenario
- **THEN** the fixture retains the scenario's state and releases its owned resources at the end of the run

#### Scenario: A test or startup failure leaves actionable evidence
- **WHEN** a test or startup step fails, including a partial start
- **THEN** Gradle reports the failed check, cleans up owned resources and captures no credentials, private data or tokens

#### Scenario: Target validation fails before mutation
- **WHEN** the target serial is missing or refers to a physical device or unconfigured emulator
- **THEN** Gradle fails before changing app, browser, launcher, trust or network state

## REMOVED Requirements

### Requirement: Gradle runs real-service integration against disposable state

**Reason**: The shared browser issuer is no longer part of the current Hibi production sign-in flow.
**Migration**: Retain Gradle, disposable state, isolation and cleanup; use a synthetic Google assertion path to exercise real Hibi API sessions and resource access.
