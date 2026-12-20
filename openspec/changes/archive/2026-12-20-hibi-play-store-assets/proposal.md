# Proposal

## Why

Hibi’s bilingual Play Store copy and graphics currently sit at the repository root, and regenerating the screenshots requires a manual test and export sequence. That process reproduced the Hibi UI but did not always reproduce the same Android status-bar pixels after a reboot.

## What Changes

- Make `app/hibi/android/play-store-assets/` the canonical home for the Play Store listing. Put the Italian and English app names, short descriptions, and full descriptions in `README.md`, along with upload and capture instructions.
- Give `it-IT` and `en-US` each an `app-icon.png`, a localized `feature-graphic.png`, and a `screenshots/` directory with four ordered Forest light phone screenshots.
- Add a documented Gradle task that captures both locales from Hibi’s real UI with synthetic data on a supported, explicitly selected emulator. Produce byte-reproducible screenshot candidates under Gradle build output; move reviewed candidates into the listing only on purpose.
- Keep the icon and feature graphics as reviewed source assets. Do not automate Play Console upload, signing, publication, or test-track changes.

## Capabilities

### New Capabilities

- `hibi-play-store-listing`: Versioned bilingual listing assets and reproducible Gradle screenshot generation.

### Modified Capabilities

None.

## Impact

- `app/hibi/android/play-store-assets/`, Android Gradle build logic, and Android instrumentation capture fixtures.
- Reuse the approved Forest light listing copy and graphics as inputs; no app feature, backend, cluster, API, or release pipeline changes.
