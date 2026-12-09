# Android hello world widget

## Purpose

Define how to verify Hibi's APK installation and updates, offline signed-out screen, and home-screen widget behavior, including automated functional and visual checks on supported Android versions.

## Requirements

### Requirement: Installable Android sample

Hibi SHALL provide an installable Android APK for Android 16 and 17 and document first installation, in-place update, and removal for the selected emulator or an authorized phone. Offline verification SHALL exercise Hibi's current unauthenticated UI, not a separate Hello World activity. The project SHALL verify in-place updates on a disposable emulator without the owner signing key.

#### Scenario: First install and launch offline

- **WHEN** a tester installs the documented verification APK on a clean Android 16 or Android 17 emulator and launches it with networking disabled
- **THEN** Hibi SHALL open to its signed-out screen and SHALL NOT require live services simply to display that screen

#### Scenario: Update an installed sample without removing the widget

- **WHEN** the update check installs a higher-version APK with the same application ID and signing certificate over the installed test APK while its widget is placed
- **THEN** the update SHALL succeed without uninstalling the old APK, the widget ID SHALL not change, and the existing widget SHALL still open Hibi

### Requirement: Discoverable home-screen widget

Hibi SHALL provide a widget that a user can add from the system launcher's widget picker. The widget SHALL display its greeting using packaged Android language resources (`Hello World` in English and `Ciao mondo` in Italian), independently of network access, a downloaded catalog, or sign-in. It SHALL open Hibi when tapped.

#### Scenario: Add and tap widget

- **WHEN** a user adds Hibi's widget from the widget picker on a supported launcher while offline
- **THEN** the greeting SHALL be visible on the Home screen in the language resolved by Android for the widget
- **AND** tapping the widget SHALL open Hibi without requiring an authenticated session

#### Scenario: Add the widget on an Italian device offline

- **WHEN** a user adds the widget on a device set to Italian while Hibi has no per-app language override and no network access
- **THEN** `Ciao mondo` SHALL be visible on the Home screen without a downloaded catalog or sign-in

### Requirement: Repeatable functional and visual verification

The project SHALL provide automated, offline Gradle verification of Hibi and its home-screen widget on Android 16 and 17 emulators. Verification SHALL report separate, actionable functional results, capture narrowly scoped app and widget screenshots, compare stable regions against approved per-profile references, and make visual differences available. It SHALL NOT require a physical phone, backend services, Android Studio UI, MCP server, or the legacy verification directory. Visual reference capture SHALL be an explicit operation and SHALL NOT silently replace approved references.

#### Scenario: Agent verifies both Android versions

- **WHEN** a tester runs the documented checks with both prepared emulator profiles
- **THEN** the results SHALL identify the Android version and report separate app and widget outcomes for each profile
- **AND** the run SHALL make the current Hibi screenshots and any visual differences available for review

### Requirement: Physical Android 16 verification

A later owner-approved Android rollout SHALL include a manual widget smoke test on one authorized physical Android 16 phone with the signed release APK. Emulator results SHALL NOT substitute for this acceptance. A physical Android 17 phone is not required.

#### Scenario: Verify the widget on a physical phone

- **WHEN** the tester installs or updates the signed release APK on the authorized Android 16 phone and adds Hibi's widget through the phone's launcher
- **THEN** the greeting SHALL be visible on the Home screen in the language resolved by Android for the widget, and tapping it SHALL open Hibi
- **AND** the tester SHALL record the phone model, Android version, launcher, and outcome without collecting private device or account data
