# Hibi Android build and verification

## Purpose

Provide distinct Hibi Android builds for distribution, real-service integration, and offline UI work, and make their automated verification available through Gradle without bespoke launcher scripts.

## Requirements

### Requirement: Hibi produces three isolated Android variants

Hibi SHALL expose only `release`, `integration`, and `design` as installable application variants. Their application IDs SHALL remain `io.calcifer.hibi.demo.phone`, `io.calcifer.hibi.demo.fixture`, and `io.calcifer.hibi.demo.design`, respectively. `release` SHALL use normal TLS and retain the existing verified HTTPS App Link URL, and exclude preview, test orchestration, test trust configuration, and fixture data. The documented distribution build SHALL fail clearly if required signing inputs or production endpoints are absent and SHALL NOT substitute a debug signer.

#### Scenario: Gradle exposes only the supported APK variants
- **WHEN** a developer inspects the installable variants in a clean checkout
- **THEN** only `release`, `integration`, and `design` SHALL be available with their documented application IDs

### Requirement: Hibi establishes a new release signing identity before broader distribution

Hibi SHALL replace the pre-distribution owner signing key once and use the new certificate as the distribution baseline thereafter. The repository SHALL track only the SOPS + Age ciphertext for the new keystore and any stored unlock credentials, encrypted to explicitly approved recipients. Plaintext signing material SHALL NOT be tracked, logged, or packaged into any APK. The documented build SHALL verify that the APK is non-debuggable and matches the new public signing fingerprint before exposing it as a distribution artifact. Any production association update or device change SHALL require separate approval.

#### Scenario: The first release under the new key requires a fresh install
- **WHEN** the first APK signed with the new key is compared with the previously installed owner-only v3 build
- **THEN** it SHALL have the same package and HTTPS callback URL, a higher version code, and a different non-debug signing certificate. An in-place update from v3 SHALL NOT be required or represented as supported.
- **AND** before the fresh install is accepted, the production Digital Asset Links association SHALL authorize the new certificate and Android SHALL verify the unchanged HTTPS App Link without a manual override.

#### Scenario: Later releases can update the app in place
- **WHEN** a later release uses the new baseline signing key, the same package and HTTPS callback, and a higher version code
- **THEN** it SHALL be eligible for in-place update from the first release signed with that baseline.

### Requirement: Design and integration remain separate from release signing

The `design` and `integration` variants SHALL build and run without access to the release signing material.

#### Scenario: Design opens without a service or sign-in
- **WHEN** a developer launches the `design` variant offline from Android Studio or the launcher
- **THEN** the existing Soglia icon SHALL open Hibi's interactive UI with sample data in memory, without launching a browser or requiring a server, script, or certificate setup

#### Scenario: Test and design variants coexist with release
- **WHEN** the variants are installed on the same Android profile
- **THEN** their local app data and launcher identities SHALL remain distinct, and opening the preview SHALL NOT affect the release account

### Requirement: Gradle runs real-service integration against disposable state

The project SHALL provide a documented Gradle entry point that prepares and executes Android integration without invoking bespoke Python or Bash scripts or requiring manually started services. The host SHALL start the real Rust authorization server and Hibi API with isolated Redis and PostgreSQL instances, disposable identities and signing material, and normal test TLS validation. It SHALL validate explicitly selected disposable Android 16 and 17 emulators before any device mutation and SHALL NOT use production endpoints, credentials, identities, or data. No production resources shall be provisioned by verification.

#### Scenario: Integration verifies browser login and protected Hibi behavior
- **WHEN** the Gradle integration check runs on the prepared Android 16 and 17 emulators
- **THEN** it SHALL exercise the real browser callback, code exchange, protected spaces and shared-space flows, and sign-in denial for an ineligible user
- **AND** it SHALL verify silent restoration after process death, one refresh for concurrent requests, successful continuation after credential rotation, and interactive recovery after renewal is denied

#### Scenario: Host services survive an app restart
- **WHEN** Hibi is stopped and relaunched within a test scenario
- **THEN** the host services SHALL retain the scenario state until it completes, and the run SHALL release the resources it owns after normal completion

#### Scenario: A test or startup failure leaves actionable evidence
- **WHEN** a test or a service startup step fails, including after only some services have started
- **THEN** the Gradle task SHALL report failure and clean up the resources already created by the run
- **AND** the evidence SHALL identify the failed check without passwords, codes, tokens, or private browser screens

#### Scenario: Target validation fails before mutation
- **WHEN** the selected serial is missing, a physical device, or not a configured disposable test emulator
- **THEN** the run SHALL fail before changing app, browser, launcher, trust, or network state on any device

### Requirement: Android verification has no legacy script dependency

The documented workflows for real-service integration and offline install, widget, in-place update, and visual verification SHALL run using Gradle with the documented host prerequisites. Intentional visual reference updates SHALL be separate from verification, and generated evidence SHALL live in build output rather than source directories.

#### Scenario: A clean checkout uses only supported entry points
- **WHEN** a developer builds an Android variant or runs either verification suite from a checkout with the documented tools and emulators
- **THEN** no current workflow SHALL require `app/hibi-android/verification/` or its Python, Bash, Java CLI, or image paths
