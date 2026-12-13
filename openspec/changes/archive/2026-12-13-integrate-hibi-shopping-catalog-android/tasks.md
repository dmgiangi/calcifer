# Tasks

## 1. Shared Shopping contract and API

- [x] 1.1 Add the optional `catalogProductId` to the shared item response schema and fixtures. Verify the contract with examples for a verified selection, a manual name matching an alias, inconsistent context and a legacy response.
- [x] 1.2 Use the existing resolved ID and product source for both Rust item creation and cart reads. Verify that only authorized space members see the association, that it survives a refresh, and that manual and unverified items keep their original response. Run backend Shopping contract and archive tests.

## 2. Android catalog and drafts

- [x] 2.1 Bundle one exact published catalog snapshot and add retrieval from the configured Hibi origin, a digest-addressed cache and atomic activation. Verify `304`, asset reuse, restart, interrupted downloads, lower revisions and corrupt or invalid objects with fixture responses.
- [x] 2.2 Index localized product names and aliases and implement deterministic suggestion ordering. Verify the exact and partial match rules, manual input, and that two products sharing an icon retain their distinct IDs and presets.
- [x] 2.3 Carry the pinned revision, locale and final input sources through the authenticated create request. Test the selection, manual, no-quantity and no-catalog paths, including a refresh during a draft, a typed preset value and existing cart retry behavior.

## 3. Android Shopping UI

- [x] 3.1 Implement the two-step add-item dialog using the existing Compose controls, cart picker and message catalogs. Verify the archived mockup flow in Italian and English, including back navigation, notes, text input and two full rows of three presets. Verify readable text and accessible controls at large font scale.
- [x] 3.2 Render a verified catalog selection in the cart using the viewing locale and supported SVG outline, with the original name underneath when it differs. Verify the original quantity and note, shared icons and the text or bullet fallback for manual, unresolved and iconless items.

- [x] 3.3 Remove the numeric step labels and show name choices in a scrollable grid with three columns and up to two visible rows. Give the manual choice the same tile size and a decorative question-mark icon. Verify the layout, scrolling and manual selection.

- [x] 3.4 Hide the Add item dialog's Refresh button without removing refresh or retry. Fit suggestion labels on one line, reducing the font only when needed. Verify both changes in Compose.

- [x] 3.5 Apply the approved centered large-icon mockup to the suggestion tiles using the active theme's tint, without a separate icon background. Verify size, alignment, and light and dark colors.

## 4. End-to-end verification and release

- [x] 4.1 Run the Android Shopping flow against disposable PostgreSQL and the real Rust API. Have one synthetic member add `Pane integrale` in Italian and another read `Wholegrain bread` in English with an icon, the original name, and unchanged quantity and note. Repeat with a manual item and an older Android response fixture.
- [x] 4.2 Build and verify the backend candidate with the exact current Shopping manifest and retained history. Validate the paired UI localization snapshots and update their revision when publishing changed wording. Use the existing publishing and deployment gates on `calcifer-cloud` and verify the deployed digest and catalog response.
- [ ] 4.3 Verify the Shopping interaction on a Samsung Galaxy A54 and record the installed signed owner APK version, version code, and installation evidence. Not verified at archive time; carried forward to [Signed owner APK and Samsung Galaxy A54 verification](../../polish-hibi-android-dialogs/tasks.md#6-signed-owner-apk-and-samsung-galaxy-a54-verification) in `polish-hibi-android-dialogs`.

### Verification notes

- Fresh API 36 emulator, `run.15575127866540389486`: Shopping contract (including legacy responses) and `shared-spaces` passed against the disposable fixture. The separate `authorized` scenario timed out waiting for the Chrome callback, so its three dependent session-restoration scenarios were skipped.
- Full-suite reruns `run.1102283142779709032` and `run.1756795082358171248`: the Shopping contract and the catalog, authorization, session-restoration, and denied-access scenarios passed. The shared-space scenario timed out waiting for Chrome's offline-consent button after the Shopping flow.
- Isolated Chrome consent run `run.7843526579831870026` passed on a fresh API 36 emulator: three eligible sign-ins displayed and submitted the real consent form, and the ineligible account was denied. This run omitted the shared-space flow.
- Full Android integration run `run.8456068952609590479` passed the Shopping contract and all seven scenarios on another fresh API 36 emulator, including all three consent submissions in `shared-spaces`. The earlier Chrome timeout was not reproduced; no underlying browser fix was verified.
- Backend publication [run 48621442338](https://github.com/dmgiangi/calcifer/actions/runs/48621442338) passed for source `7c56b4fb97ab0393b83f6fe3779cb343bbe971c8`. The anonymously fetched image `ghcr.io/dmgiangi/hibi-backend@sha256:8966ac2d89d0eb9d79a7c3e2bfaf971da438fd4721c00365434d3e517a6a1bb1` contained the exact predecessor Shopping revisions 1 and 2. A same-revision disposable PostgreSQL upgrade preserved SQLx 1–5, both product lookups and all 45 asset references. Both UI snapshots passed the localization gate at revision 5 against published revision 4.
- Cloud digest-only promotion `c43a183392fd31798f1b7a8b68592edc1fa1db62` reconciled successfully and the single ready pod reported the published manifest digest. Verified normal TLS, the exact revision 2 manifest and bodyless `304`, all 44 distinct current and historical objects, exact UI localization revision 5 in both languages (including `304`s), and `401` responses from protected routes.
- The signed owner APK `0.1.10` (version code 10) passed release signing and `lintIntegration` (0 errors, 9 warnings). On the Galaxy A54 it upgraded version 9 in place with the same certificate. The installed APK matched SHA-256 `fcf198d1f9415b609d4a2e5391a12ad46c95f8886ae0449946dfbc40045f3f43`; the production App Link remained verified. This records the version 10 installation, not the APK used for the later owner-reported Shopping check.
- The 3.3 dialog changes passed five focused Compose tests on the API 36 emulator (grid layout and scrolling, manual save, bilingual navigation and presets at large font scale, cart recovery, and localized cart rows). One earlier run failed before the large-font test reached Shopping because the Compose hierarchy was not available; the isolated rerun and the final five-test run passed. `lintIntegration` reported 0 errors and 9 warnings. These changes have not been built or installed as a new owner APK.
- The 3.4 changes passed four focused Compose tests on the API 36 emulator, including label sizing and ellipsis, cart refresh without the button, and unchanged refresh in the invitations dialog.
- The 3.5 changes passed four focused Compose tests on the API 36 emulator. The tests verified the 52 dp icon bounds, centered positioning, matching icon and tile backgrounds in light and dark Terra, scrolling, and the existing Shopping flows.
- Verification found that Android accepted a malformed SVG `viewBox` with repeated commas. The new regression test reproduced the mismatch before the fix. After the fix, 16 focused Shopping tests passed on the API 36 emulator and `lintIntegration` reported 0 errors and 9 warnings. Build-logic checks, six Rust Shopping tests against disposable PostgreSQL, and the contract and catalog validators also passed. No physical device was connected; this verification did not build or install a new signed owner APK or complete task 4.3.
- The owner subsequently reported completing the physical-device Shopping interaction check. The locally retained signed owner APK verifies and matches the hash recorded for the earlier version 10 installation. The version and installation evidence for the APK used in the owner's check are not yet recorded, so task 4.3 remains unverified. Archiving this change does not complete that task.
