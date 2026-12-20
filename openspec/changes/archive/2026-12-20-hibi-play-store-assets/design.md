# Design

## Context

The Android integration tests already render the real Compose screens in Italian and English with a fake transport and explicitly select Forest light. They currently capture the whole display; a comparison found that two of eight previously saved PNGs differed only in the Android status bar. The Android project also has Gradle build logic for guarding offline capture on pinned disposable AVDs and keeping reviewed image references separate from build evidence.

## Goals / Non-Goals

**Goals:** Make the source listing easy to browse and provide a repeatable, offline command whose output can be reviewed before updating it.

**Non-Goals:** Do not generate the icon or feature graphics as part of screenshot capture, automate Console operations, or capture other device formats. Do not introduce an app variant or change release or ordinary test behavior.

## Decisions

1. **One listing README, two self-contained upload folders.** Keep the localized app name, short and full text, shared metadata, and upload order in `play-store-assets/README.md`. Each locale has `app-icon.png`, `feature-graphic.png`, and `screenshots/{01-spaces,02-list,03-search,04-quantity}.png`. Use the same reviewed icon bytes in both locale folders; that small duplication makes each folder self-contained and avoids symlinks. Preserve the existing localized feature graphics rather than making their design part of the capture pipeline.
2. **One opt-in Gradle capture task.** Run `./gradlew :app:capturePlayStoreScreenshots -PhibiEmulatorSerial=<serial> -PhibiAvdProfile=hibi-api36` from `app/hibi/android/`. Wire the integration APK and its test APK through Android Gradle artifact providers and reuse the offline verification device checks where practical. Initially accept only the documented pinned `hibi-api36` profile (revision-7 Android 16 image, 1080 × 1920 / 420 dpi, SwiftShader). Check the exact serial and emulator profile before device mutation; do not launch or stop an emulator owned by the caller. Run only the two capture methods, not connected tests across all ADB devices or the real-service integration suite.
3. **Normalize the capture, not the app.** Use explicit locale, Forest light, normal text scaling, stable synthetic fixtures and Compose synchronization. For this path only, crop out status and navigation bars using safe insets and center the unscaled content on a fixed 1080 × 1920 canvas filled from the unobstructed background of the captured Forest light screen (including dialog dimming). This avoids simulated status icons and preserves dialog and menu geometry. Require the expected Hibi window state before capture; report interference from a system overlay rather than accepting or masking it. Encode opaque RGB with fixed options and no variable PNG metadata using the pinned project JDK. Record the tested capture toolchain and verify byte equality on two runs separated by an emulator restart; do not claim identical PNGs on other toolchains.
4. **Stage then review.** Pull only the allowlisted capture files into a fresh run directory, check instrumentation outcome, names, format and PNG sizes, and publish the candidate set to `app/build/outputs/play-store-screenshots/<locale>/screenshots/` only after all eight pass. Report the output path and leave existing listing assets untouched. A maintainer reviews a candidate set and copies screenshots into the source listing explicitly; a failed attempt must not make an old set appear fresh.

## Risks / Trade-offs

- [Emulator startup overlays or unstable frames] → Use the pinned disposable profile, wait for the expected UI state and fail with a specific capture diagnostic if a foreign window obstructs it.
- [Renderer or encoder upgrades change bytes] → Treat those versions as capture inputs and compare hashes for all eight outputs when qualifying a profile; review intentional toolchain or app updates before replacing any approved images.
- [Existing images have system chrome] → Review and promote the first normalized captures rather than expecting them to match the earlier root PNGs. The icon and localized feature graphics are independent reviewed assets.

## Migration Plan

Use the existing root listing text and graphics as migration inputs, verify the new README and relative paths, then generate and review the first normalized screenshots for both locale directories. Use the nested location as the only canonical listing; remove the old root copies only after their contents are migrated and cleanup is authorized. Keep screenshot promotion and any Play Console upload separate. Rollback is a Git change to the listing and task only; no app or backend state needs migration.
