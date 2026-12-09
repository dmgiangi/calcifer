# Tasks

## 1. Shared catalog

- [x] 1.1 Inventory app-owned copy across sign-in, shell, appearances, spaces, invitations, shopping and accessibility; create paired `en` and `it` catalogs with stable keys, matching argument contracts and an initial shared revision. Verify the inventory covers the current native flows and excludes user content and browser-owned copy.
- [x] 1.2 Define the v1 envelope, template subset and shared validation checks. Verify that mismatched keys or revisions, invalid plural or placeholder contracts and oversized documents are rejected, and that the initial pair passes.

## 2. Backend delivery

- [x] 2.1 Embed the shared documents in the Rust binary and serve them on the public catalog route. Verify the exact JSON bytes and locale, per-locale validators, conditional `304`, malformed and unsupported locale handling, and unchanged authorization and cache headers on private routes in Rust tests.
- [x] 2.2 Add the exact catalog GET to the `calcifer-cloud` Hibi ingress and the corresponding allowlist for the disposable integration proxy. Verify rendered routing permits the required path and method only, does not add a Home route, and does not open probe, callback or neighboring paths.
- [x] 2.3 Add a publication check against the last published catalog source and document revision ownership, backend-first rollout and higher-revision wording rollback. Verify unchanged catalog content can be rebuilt, changed content cannot reuse a published revision, and restoring earlier wording with a new higher revision passes using isolated checks.

## 3. Android localization and updates

- [x] 3.1 Package both shared catalogs as tracked Gradle inputs in the existing Android variants, declare the Android per-app language choices, and translate widget and Android-managed resources. Verify packaged snapshot bytes match the shared files and locale selection covers regional variants, per-app override, ordered system preferences and unsupported-locale fallback.
- [x] 3.2 Add the Android catalog resolver and format app-owned messages at the presentation boundary. Migrate sign-in, shell, spaces, invitations, shopping and accessibility to keys and typed arguments. Verify Italian and English plural and dialog cases, translated errors and accessibility labels, and preservation of user-authored values and invitation codes.
- [x] 3.3 Add a bounded credential-free conditional HTTPS fetch and atomic local cache. Verify newer revisions survive process restart, equal or older revisions do not replace the active catalog, a newer bundled snapshot beats an older cache, and `304`, network errors, invalid templates, wrong locale and unsupported schema preserve usable text. Verify same-language fallback for a known key missing from an otherwise valid download.
- [x] 3.4 Wire revalidation to the initial foreground entry, subsequent returns and effective locale changes; keep the design variant offline. Verify scheduling coalesces overlapping checks, does not fetch on navigation or protected content refresh, ignores former-locale results, and preserves drafts, navigation, sign-in and pending actions when wording changes.

## 4. End-to-end verification and documentation

- [x] 4.1 Extend the documented Gradle offline verification on disposable Android 16 and 17 profiles to assert the signed-out UI and widget in Italian and English. Preserve tap-to-open and in-place update coverage, pin fixture languages for existing English assertions and visual references, and review Italian layout and accessibility without silently replacing references.

  Android 16 report `verify-en-US-13232258204274613111`: the app and widget functional checks passed, but the pixel comparison did not pass (594 differing pixels for the app, 127 for the widget). Review of the diff images showed differences at glyph edges, with no observed change in layout or wording. The approved reference images were not updated.

- [x] 4.2 Exercise catalog delivery on the existing disposable real-service integration path. Verify unauthenticated catalog access, visible application of a newer revision on foreground entry without reinstalling, persistence across relaunch, and regression coverage for browser sign-in and protected data. Use only fixture services, identities and emulators.
- [x] 4.3 Review the catalog and Android/operations documentation against the verified flow. Verify an operator can identify the APK snapshot, publish a wording-only revision or a higher-revision rollback, and distinguish isolated verification, the separately recorded production backend rollout, and the later owner-approved physical-device smoke.

## 5. Production backend rollout

- [x] 5.1 Publish the initial catalog image with the Hibi backend workflow; verify its manifest digest, source provenance, architecture and anonymous availability. [Workflow run 48311653668](https://github.com/dmgiangi/calcifer/actions/runs/48311653668) smoke-tested and published `0.1.0-android-localization.1` from `f99815dc6be44ae0e4e70fb7522e338c8fffcc2c`. Anonymous inspection confirmed `linux/amd64` and `sha256:7b8782e8de5498ed584ed85254b6bc922dcab9b33d7d88dc3382d33c28c724b0`.
- [x] 5.2 Promote that digest and the exact catalog GET route through the existing Cloud Hibi Flux Kustomization. Cloud applied `6b9121b6b6125684824918010240c280cdcd9a57` on 2026-12-09; Flux, the single updated pod on the verified digest, and the certificate were Ready. Normal public HTTPS returned byte-identical revision-1 `it` and `en` catalogs (`200`, matching locale and distinct validators) and bodyless conditional `304`s. Unauthenticated spaces and time remained `401` with `no-store`; health and callback remained `404`, as did POST and the neighboring catalog path. App Links remained `200`. No APK, database, issuer, backup, or Home-cluster configuration changes were made.

## 6. Account wheel language picker

- [x] 6.1 Add the Language action and accessible single-choice dialog backed by Android's app locale. Added paired labels in catalog revision 2 and documented how to switch or clear the override.
- [x] 6.2 Verify English → Italian → Follow system, selected state, dismissal, unchanged device language, and preservation of the signed-in session, active space and open cart with the real isolated services. All 7 Android 17 integration scenarios passed (`run.12609563165831855919`), including the signed-in language switch and cart preservation without repeated private API calls. Offline design checks also passed on Android 16 and 17; the full Android 16 authenticated suite was not rerun after the test fix.
- [x] 6.3 Produce a signed release AAB and APK and install the newer APK in place on the owner-approved Samsung. Release `0.1.6` (version code 6) started successfully, retained the existing app locale preference, and still has a verified App Link. Owner-authenticated production acceptance is separate.
