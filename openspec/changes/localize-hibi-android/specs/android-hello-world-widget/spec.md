# Spec Delta

## MODIFIED Requirements

### Requirement: Discoverable home-screen widget

Hibi SHALL provide a widget that a user can add from the system launcher's widget picker. The widget SHALL display its greeting using packaged Android language resources (`Hello World` in English and `Ciao mondo` in Italian), independently of network access, a downloaded catalog, or sign-in. It SHALL open Hibi when tapped.

#### Scenario: Add and tap widget

- **WHEN** a user adds Hibi's widget from the widget picker on a supported launcher while offline
- **THEN** the greeting SHALL be visible on the Home screen in the language resolved by Android for the widget
- **AND** tapping the widget SHALL open Hibi without requiring an authenticated session

#### Scenario: Add the widget on an Italian device offline

- **WHEN** a user adds the widget on a device set to Italian while Hibi has no per-app language override and no network access
- **THEN** `Ciao mondo` SHALL be visible on the Home screen without a downloaded catalog or sign-in

### Requirement: Physical Android 16 verification

A later owner-approved Android rollout SHALL include a manual widget smoke test on one authorized physical Android 16 phone with the signed release APK. Emulator results SHALL NOT substitute for this acceptance. A physical Android 17 phone is not required.

#### Scenario: Verify the widget on a physical phone

- **WHEN** the tester installs or updates the signed release APK on the authorized Android 16 phone and adds Hibi's widget through the phone's launcher
- **THEN** the greeting SHALL be visible on the Home screen in the language resolved by Android for the widget, and tapping it SHALL open Hibi
- **AND** the tester SHALL record the phone model, Android version, launcher, and outcome without collecting private device or account data
