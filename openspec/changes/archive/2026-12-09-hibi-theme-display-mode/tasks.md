# Tasks

## 1. Appearance

- [x] 1.1 Store an independent display mode and resolve it for the shared palette and system bars.
- [x] 1.2 Add localized, independently selected Palette and Mode groups to Account → Theme and update the Android usage guide.

## 2. Verification

- [x] 2.1 Verify both mode overrides, persistence and Follow system with the existing Compose instrumentation, and check the selector in a rebuilt Hibi Design APK.

## 3. Solar System palette extension

- [x] 3.1 Scaffold nine separate Kotlin files with one `HibiTheme` object per new palette and stable IDs, then assign one agent per palette to populate both 11-token `ShellColors` variants in its own file.
- [x] 3.2 Register all palettes in the specified order using the existing persistence and preview. Update the shared EN/IT labels and bump both catalogs to revision 4, document the choices in the Android README, and place Mode above Palette as separate radio groups in the same scrollable popup. Keep preview in place and the last palette and Done reachable in compact layouts.
- [x] 3.3 Add and run contrast tests for every specified pair in both variants of all nine new palettes. Add and run focused Compose tests for group order and independent radio selection, scrolling to Neptune and previewing it without losing scroll or closing the popup, and restoring palette and mode independently after activity recreation without resetting navigation. Targeted instrumentation passed on Android 16 and 17, including a compact landscape Android 17 run at 200% text size.

## Release acceptance

The user approved Hibi 0.1.8 and confirmed that the signed APK with localization catalog revision 4 was installed on their phone and that Android confirmed the App Link. This acceptance does not record separate manual checks of individual flows.
