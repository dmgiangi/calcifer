# Hibi Play Store listing

## Purpose

Keep Hibi’s Italian and English Google Play listing assets together and let maintainers reproduce the storefront screenshots offline with Gradle.

## Requirements

### Requirement: The Android project contains a complete bilingual Play Store listing

`app/hibi/android/play-store-assets/README.md` SHALL contain the copy-ready app name, short description and full description for `it-IT` and `en-US`, shared listing details, and instructions for regenerating and uploading the assets. Each locale SHALL have its own `app-icon.png`, `feature-graphic.png`, and a `screenshots/` directory containing four ordered phone screenshots. Listing copy SHALL distinguish the app’s current features from future work.

#### Scenario: A maintainer prepares either language in Play Console

- **WHEN** the maintainer opens the README and the corresponding locale directory
- **THEN** they find the name, short description and full description within the 30, 80 and 4,000 character limits, a 512 × 512 RGBA PNG icon, a 1024 × 500 RGB PNG feature graphic, and the documented order and localized alternative text for the four phone screenshots

### Requirement: Gradle generates both sets of storefront screenshots offline

A documented Gradle task SHALL build and run the Android capture tests against an explicitly selected disposable emulator using synthetic data and Hibi’s real UI. It SHALL generate `01-spaces.png`, `02-list.png`, `03-search.png` and `04-quantity.png` under `<locale>/screenshots/` in Gradle build output for each locale. Every image SHALL be a 1080 × 1920 RGB PNG without transparency, below the Play Console size limit, showing the localized interface and fixture data in Forest light. The generator SHALL NOT contact production services or Play Console, require sign-in or release signing credentials, or mutate a physical device.

#### Scenario: A maintainer generates screenshot candidates

- **WHEN** the Gradle task succeeds on the documented emulator with the required tools
- **THEN** build output contains exactly eight screenshot candidates, covering the shared-space picker, expanded shopping list, catalog search and quantity selection in both locales
- **AND** the versioned listing copy, icon, feature graphics and approved screenshots are unchanged

#### Scenario: The capture cannot produce a complete current set

- **WHEN** the target is missing or unsupported, instrumentation fails, a system overlay interrupts the capture, or any expected image is missing or invalid
- **THEN** Gradle fails with an actionable diagnostic and does not present stale or partial images as a successful set
- **AND** target preflight rejects physical devices and unsupported emulator profiles before installing or modifying apps on them

### Requirement: Storefront screenshots are byte reproducible within the supported capture profile

The screenshot generator SHALL exclude variable Android system chrome and produce byte-identical PNGs for the same APKs, localized fixture data, pinned emulator profile and encoding toolchain, including across a clean emulator restart. Reproducibility SHALL be checked for all eight outputs, not only a subset or the decoded pixels.

#### Scenario: The same inputs are captured after restarting the emulator

- **WHEN** a maintainer generates both locale sets, restarts the supported emulator, and generates them again from identical inputs
- **THEN** the two sets contain the same file names and each corresponding PNG compares equal byte for byte, regardless of Android status-bar time or connectivity indicators
