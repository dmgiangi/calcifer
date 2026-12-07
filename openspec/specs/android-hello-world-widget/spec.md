# Android hello world widget

## Purpose

Establish a native Android sample that verifies APK installation and updates, home-screen widget behavior, and autonomous functional and visual testing on the supported Android versions.

## Requirements

### Requirement: Installable Android sample

The project SHALL produce a signed debug APK from the command line for Android 16 and 17. The sample SHALL display `Hello World` without a network connection. The project SHALL document first installation, in-place update, and removal for a selected emulator or an authorized phone.

#### Scenario: First install and launch offline

- **WHEN** a tester installs the debug APK on a clean Android 16 or Android 17 test device and launches it with networking disabled
- **THEN** the app opens and displays `Hello World`

#### Scenario: Update an installed sample without removing the widget

- **WHEN** a tester installs a newer APK with the same application ID and signing certificate over the current sample with its widget placed
- **THEN** the update succeeds without uninstalling the old build and the existing widget still opens the app

### Requirement: Discoverable home-screen widget

The sample SHALL provide a widget that a user can add from the system launcher's widget picker. The widget SHALL display `Hello World` independently of network access and open the sample when tapped.

#### Scenario: Add and tap widget

- **WHEN** a user adds the sample's widget from the widget picker on a supported launcher
- **THEN** `Hello World` is visible on the Home screen
- **AND** tapping the widget opens the sample app

### Requirement: Repeatable functional and visual verification

The project SHALL provide automated command-line verification for the app and home-screen widget on Android 16 and 17 emulators. The verification SHALL expose actionable functional results and app and widget screenshots, and compare stable regions against approved visual references. The automated tests SHALL NOT require a physical phone, backend service, Android Studio UI, or MCP server.

#### Scenario: Agent verifies both Android versions

- **WHEN** an agent runs the documented checks with the two prepared emulator profiles
- **THEN** the results identify the Android version and report separate app and launcher-widget outcomes for each profile
- **AND** the run makes the screenshots and any visual differences available for review

### Requirement: Physical Android 16 verification

The first iteration SHALL include a separate manual installation and widget smoke test on one owner-authorized physical Android 16 phone. Emulator results SHALL NOT substitute for this check. A physical Android 17 phone is not required.

#### Scenario: Verify the widget on a physical phone

- **WHEN** the tester installs the debug APK on the authorized Android 16 phone and adds the widget through the phone's launcher
- **THEN** `Hello World` is visible on the Home screen and tapping the widget opens the app
- **AND** the tester records the phone model, Android version, launcher, and outcome
