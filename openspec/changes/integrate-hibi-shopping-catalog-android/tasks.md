# Tasks

## 1. Shared Shopping contract and API

- [ ] 1.1 Add the optional `catalogProductId` to the shared item response schema and fixtures. Verify the contract with examples for a verified selection, a manual name matching an alias, inconsistent context and a legacy response.
- [ ] 1.2 Use the existing resolved ID and product source for both Rust item creation and cart reads. Verify that only authorized space members see the association, that it survives a refresh, and that manual and unverified items keep their original response. Run backend Shopping contract and archive tests.

## 2. Android catalog and drafts

- [ ] 2.1 Bundle one exact published catalog snapshot and add retrieval from the configured Hibi origin, a digest-addressed cache and atomic activation. Verify `304`, asset reuse, restart, interrupted downloads, lower revisions and corrupt or invalid objects with fixture responses.
- [ ] 2.2 Index localized product names and aliases and implement deterministic suggestion ordering. Verify the exact and partial match rules, manual input, and that two products sharing an icon retain their distinct IDs and presets.
- [ ] 2.3 Carry the pinned revision, locale and final input sources through the authenticated create request. Test the selection, manual, no-quantity and no-catalog paths, including a refresh during a draft, a typed preset value and existing cart retry behavior.

## 3. Android Shopping UI

- [ ] 3.1 Implement the two-step add-item dialog using the existing Compose controls, cart picker and message catalogs. Verify the archived mockup flow in Italian and English, including back navigation, notes, text input and two full rows of three presets. Verify readable text and accessible controls at large font scale.
- [ ] 3.2 Render a verified catalog selection in the cart using the viewing locale and supported SVG outline, with the original name underneath when it differs. Verify the original quantity and note, shared icons and the text or bullet fallback for manual, unresolved and iconless items.

## 4. End-to-end verification and release

- [ ] 4.1 Run the Android Shopping flow against disposable PostgreSQL and the real Rust API. Have one synthetic member add `Pane integrale` in Italian and another read `Wholegrain bread` in English with an icon, the original name, and unchanged quantity and note. Repeat with a manual item and an older Android response fixture.
- [ ] 4.2 Build and verify the backend candidate with the exact current Shopping manifest and retained history. Validate the paired UI localization snapshots and update their revision when publishing changed wording. Use the existing publishing and deployment gates on `calcifer-cloud` and verify the deployed digest and catalog response.
- [ ] 4.3 Build a signed owner APK with a higher version code and run the existing Android regression checks. Update the Samsung Galaxy A54 in place and verify the installed APK, suggestions, manual fallback, presets and display of a saved selection. Record the results.
