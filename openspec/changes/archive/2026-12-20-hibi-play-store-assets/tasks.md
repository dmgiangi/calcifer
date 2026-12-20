# Tasks

## 1. Organize the bilingual listing

- [x] 1.1 Create `app/hibi/android/play-store-assets/README.md` from the existing listing text, preserving the localized copy, shared fields, upload order and alternative text. Verify both sets of copy fit the Play Console limits and README paths resolve once the localized folders are populated.
- [x] 1.2 Place the reviewed icon and localized feature graphics in `it-IT/` and `en-US/`. Verify the two icons have identical bytes and that both locale folders have a 512 × 512 RGBA icon and a 1024 × 500 RGB feature graphic.

## 2. Generate screenshot candidates with Gradle

- [x] 2.1 Adapt the two Android listing capture tests to produce the four named Forest light screens per locale from deterministic fixtures, excluding system chrome without changing the other capture tests. Verify the Italian and English instrumentation methods pass and the images show the expected localized screens without a system overlay or clipped controls.
- [x] 2.2 Add `:app:capturePlayStoreScreenshots` in Android Gradle build logic, using the integration and instrumentation APKs, explicit ADB target preflight, and the pinned offline emulator profile. Verify that running the task without a serial or with an unsupported target fails before device mutation and that a valid run needs neither production access nor signing secrets.
- [x] 2.3 Implement RGB PNG normalization and validation, and export only a complete fresh set to `app/build/outputs/play-store-screenshots/`. Verify the expected locale paths, file names, dimensions, color mode and size limits and exercise rejection of missing or invalid outputs and failed instrumentation without modifying the reviewed listing.

## 3. Qualify the output and complete the listing

- [x] 3.1 Run the Gradle task twice with identical inputs, restarting the supported emulator between runs, and compare all eight files byte for byte. Document the exact command, toolchain versions and review/promotion step in `play-store-assets/README.md`.
- [x] 3.2 Review and copy the generated screenshots into each locale’s `screenshots/` directory; verify every asset named in the README exists and verify icon and feature graphic bytes are unchanged by screenshot generation. Treat the old root files as superseded after verifying the migration; remove them only with authorization.
