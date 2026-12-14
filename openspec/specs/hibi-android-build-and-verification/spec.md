# Hibi Android build and verification

## Purpose

Provide distinct Hibi Android builds for distribution, real-service integration, and offline UI work, and make their automated verification available through Gradle without bespoke launcher scripts.

## Requirements

### Requirement: Hibi produces three isolated Android variants

Hibi SHALL expose only `release`, `integration`, and `design` as installable application variants. Their application IDs SHALL be `tech.calcifer.hibi`, `io.calcifer.hibi.fixture`, and `io.calcifer.hibi.design`, respectively. `release` SHALL use normal TLS, the canonical API origin, and production Google sign-in, without fixture state, test trust, preview or orchestration. The documented distribution build SHALL fail clearly if required signing inputs, production endpoints or the configured Google client ID are absent and SHALL NOT substitute a debug signer. The retired Calcifer sign-in callback SHALL NOT be registered by the new release.

#### Scenario: Gradle exposes only the supported APK variants
- **WHEN** a developer inspects the installable variants in a clean checkout
- **THEN** only `release`, `integration`, and `design` are available with their documented application IDs

### Requirement: Hibi establishes a new release signing identity before broader distribution

Hibi SHALL retain the established owner release signing certificate as its baseline. The repository SHALL track only the SOPS + Age ciphertext for the owner keystore and stored unlock credentials, encrypted to approved recipients. Plaintext signing material SHALL NOT be tracked, logged or packaged. The release check SHALL verify the non-debuggable package and public signing fingerprint. Google sign-in SHALL NOT depend on an Android App Link or a Digital Asset Links association. A new association is out of scope. Owner-device installation SHALL require separate approval.

#### Scenario: The first release under the new key requires a fresh install
- **WHEN** the first APK signed with the established release key is compared with the earlier owner-only v3 build
- **THEN** its signing certificate is different and in-place update from v3 is not supported. This historical migration does not authorize a new signing key for this change.

#### Scenario: The first APK under the final application ID is installed
- **WHEN** the owner installs the signed `tech.calcifer.hibi` APK with the baseline certificate
- **THEN** Android installs it separately from `io.calcifer.hibi.demo.phone` and `io.calcifer.hibi`, without clearing or transferring either installation's session, settings, or widget
- **AND** the release manifest does not register the retired Calcifer callback

#### Scenario: Later releases can update the app in place
- **WHEN** a later release uses `tech.calcifer.hibi`, the same signer and a higher version code
- **THEN** it is eligible for an in-place update of that app without clearing application data or removing the widget

### Requirement: Design and integration remain separate from release signing

The `design` and `integration` variants SHALL build and run without access to the release signing material.

#### Scenario: Design opens without a service or sign-in
- **WHEN** a developer launches the `design` variant offline from Android Studio or the launcher
- **THEN** the existing Soglia icon SHALL open Hibi's interactive UI with sample data in memory, without launching a browser or requiring a server, script, or certificate setup

#### Scenario: Test and design variants coexist with release
- **WHEN** the variants are installed on the same Android profile
- **THEN** their local app data and launcher identities SHALL remain distinct, and opening the preview SHALL NOT affect the release account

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

### Requirement: Android verification has no legacy script dependency

The documented workflows for real-service integration and offline install, widget, in-place update, and visual verification SHALL run using Gradle with the documented host prerequisites. Intentional visual reference updates SHALL be separate from verification, and generated evidence SHALL live in build output rather than source directories.

#### Scenario: A clean checkout uses only supported entry points
- **WHEN** a developer builds an Android variant or runs either verification suite from a checkout with the documented tools and emulators
- **THEN** no current workflow SHALL require `app/hibi-android/verification/` or its Python, Bash, Java CLI, or image paths
