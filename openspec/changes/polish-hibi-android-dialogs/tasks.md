# Tasks

The owner's explicit start of apply opens this change's backend release window on `calcifer-cloud`; editing the plan does not. Complete the remaining implementation and release tasks in the same apply. Resolve ordinary implementation and visual doubts with the simplest spec-compatible choice, record it, and continue. Do not bypass mandatory release checks, permissions or human gates; if one blocks completion, record the exact blocker and leave the affected task unchecked.

## 1. Shared Android dialog appearance

- [ ] 1.1 Apply the shared 10 dp dialog shape and one outer shadow, keeping the existing scrim and dismissal behavior. Compare Shopping, a space action, Theme and Language in Hibi Design or integration screenshots; check that the shadow is neither clipped nor doubled in light and dark modes.
- [ ] 1.2 Apply the shared 6 dp field and button shape inside Hibi dialogs only. Verify that pressed and focus visuals follow the new shape, and that controls retain their 48 dp minimum touch targets and existing semantics.

## 2. Tonal controls

- [ ] 2.1 Soften enabled tonal text and icons without changing the tinted background or primary and destructive colors. Verify contrast in all 22 palette/mode combinations, including pressed and focused states, and check visible focus, press feedback and the distinct disabled state.

## 3. Shopping cart rows and regression checks

- [ ] 3.1 Implement the fixed leading slot for the catalog icon or neutral bullet, the shared name and note alignment, and trailing quantities. Verify mixed catalog and manual rows, missing icons, localized original-name captions and wrapping at large font sizes against the cart mockup.
- [x] 3.2 Inset each cart header icon by 6 dp and keep the expanded rule aligned with the cart title. Verify both expanded and closed header spacing.
- [x] 3.3 Make a deliberate right swipe the only deletion entry point: open confirmation only for carts, and delete a single item directly on release. Verify both targets, cart cancellation and confirmation, icon/list behavior, unchanged cart taps and vertical refresh, and that other gestures do not initiate deletion.
- [ ] 3.4 Run focused Compose checks for dialog scrolling, dismissal and keyboard reachability, Shopping suggestion selection, and cart-row layout and actions. Capture light/dark comparisons against both mockups and run `lintIntegration`.

## 4. Personal cart ordering

- [x] 4.1 Add the additive migration and authenticated move endpoint. Cover oldest-first fallback, persistence, account/space isolation, added/deleted carts and invalid moves in the PostgreSQL contract tests.
- [x] 4.2 Add Android hold-and-drag ordering, accessible move actions and first-cart preselection. Verify saving, cancellation or failure, refresh, and that tap, swipe-to-delete and existing draft destinations still work.

## 5. Release and verify the backend on calcifer-cloud

- [ ] 5.1 Prepare the exact release candidate with `6_shopping_cart_positions.sql`. Follow the backend runbook: verify the actual immutable predecessor and retained catalog bytes, validate the paired localization revisions, run the release gates and verify a recent isolated Cloud database restore including the additive migration and cart ordering. Record the tested source and predecessor digest.
- [ ] 5.2 Publish with `.github/workflows/publish-hibi-backend.yaml`. Record the verified immutable `linux/amd64` manifest digest and promote it through `clusters/calcifer-cloud/apps/hibi-shared-spaces-candidate/backend/deployment-patch.yaml` and the existing Flux workflow. Keep the catalog maintenance, backup and rollback checks required by the runbook. Do not publish or promote if a mandatory release gate fails.
- [ ] 5.3 Verify Flux readiness, the serving digest, the migration ledger and read-only HTTPS/catalog and authenticated Shopping responses. Verify write behavior with synthetic data on disposable PostgreSQL, not by deleting or reordering production data. Record evidence without exposing secrets or personal data. Do not mark release complete until the verified digest is serving.

## 6. Signed owner APK and Samsung Galaxy A54 verification

- [ ] 6.1 Build the final signed owner `release` APK (`io.calcifer.hibi.demo.phone`) using the existing signing process. Run the Android regression checks, verify the signature, and record the source revision, `versionName`, `versionCode`, public signing certificate fingerprint and APK SHA-256. Use a version code higher than the one installed on the Galaxy A54.
- [ ] 6.2 After the backend release is verified, identify the owner-authorized Galaxy A54 explicitly and check its installed version and signer. Install the exact APK as an in-place update (`adb install -r` with the explicit device selector), without uninstalling or clearing data. Verify the installed version, signer and APK hash, and confirm the app and verified App Link still open. If the device is unavailable or signing/version checks fail, leave verification open and record the reason.
- [ ] 6.3 On that exact installed build, verify light and dark dialog appearance, catalog suggestions and scrolling, manual fallback, quantity presets, and the icon and localized text of a saved catalog item. Check that the first cart is preselected and that cart swipe opens confirmation and can be cancelled. Exercise reorder persistence and direct item removal only with explicitly authorized disposable test data; otherwise record those device checks as pending. Record which checks were run on the phone and which were verified only in fixtures. This carries forward the uncompleted device evidence from `integrate-hibi-shopping-catalog-android`.
