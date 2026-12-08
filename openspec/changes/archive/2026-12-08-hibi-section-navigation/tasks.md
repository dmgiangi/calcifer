## 1. Android navigation

- [x] 1.1 Build the section previews and selectors with accessible tap paths, and show shared Shopping when included.
- [x] 1.2 Connect the shell to authenticated spaces and persist the destination per account without changing authorization.
- [x] 1.3 Open space management actions as centered dialogs from Spaces, without replacing the current section.
- [x] 1.4 Share a fixed-spacing rotating wheel across Spaces, Account, Sections and Shopping Actions. Keep drag active even with one item, provide a tap path to overflow, and keep Close, outside-tap and Back dismissal consistent with the compact list fallback.
- [x] 1.5 Remove Android Diagnostics and server-time requests; keep Sign out in Account.
- [x] 1.6 Add the Theme action and shared Terra and Forest palettes with installation-local persistence.

## 2. Verification

- [x] 2.1 Verify the revised navigation, including Account rotation, overflow by tap, dismissal and compact fallback; build and lint the design APK.
- [x] 2.2 Review reachability and gesture comfort with a thumb on a physical phone before release.
- [x] 2.3 Verify browser sign-in, restoration and renewal on Android 16 and 17 with real protected spaces requests instead of Diagnostics/time, retaining denied sign-in and renewal coverage.

## 3. Backend compatibility

- [x] 3.1 Keep the exact `GET /api/v1/time` method, authentication, scope and bodies. Add and test the RFC 9745 `Deprecation` header; document spaces as the app-facing API and retain the time compatibility smoke.

## Verification evidence

- Android build 10: design build and lint passed; all 26 `HibiSpacesTest` checks passed on Android 16, including tap on the visible label, RTL placement, single-item rotation and outside dismissal.
- Local real-service reports passed all six scenarios on Android 17 (`run.13088281395303325497`) and Android 16 (`run.6804003853817527473`), in separate runs. Previous Android 16 runs stopped after the issuer showed offline consent in shared spaces, or after the issuer redirected the denied-user scenario to login. No token exchange was observed in either failure. The latest run did not reproduce them; the test now captures allowlisted browser timeout states if they recur.
- The owner confirmed that the one-handed navigation check passed with Hibi Design version 10 on a Samsung SM-A546B (Android 16). This is not the signed production APK or the production smoke.
