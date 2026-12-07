# Tasks

## 1. Prerequisites and Native OAuth Client

- [x] 1.1 Verify that the Hibi Android prototype builds and that an isolated Rust Authorization Server can complete interactive authorization with independent local credentials and catalog group policies. Record the applicable prerequisite changes; do not require a production cutover.

  Prerequisite gate supplied by the orchestrator: `add-android-hello-world-widget` debug APK (`io.calcifer.hibi.demo`) built and launcher checks passed on API 36 and 37; the physical-phone widget smoke test is recorded in the widget archive. `migrate-authorization-server-to-rust` and `add-multi-user-local-authentication` (`b9bef15`) passed isolated interactive local-password, group and Google-method checks with exact pinned rollback. No production cutover.
- [x] 1.2 Before any Hibi activation, confirm `release-rust-native-oidc-support` is accepted and archived. That change owns generic public-client implementation and standalone issuer verification; local Hibi fixture testing does not require a live rollout.

  Confirmed `openspec/changes/archive/2026-12-07-release-rust-native-oidc-support/tasks.md`. This closes only the issuer prerequisite; production registration, backend deployment, and phone acceptance have their own evidence.
- [x] 1.3 Verify the isolated Hibi registration and Hibi-specific contract: exact fixture callback, secretless `S256` code exchange, `hibi-users` eligibility, and an access token with the expected issuer, `hibi-api` audience, explicit type, `hibi-android` client binding and `hibi.time.read` scope, distinct from the ID token. See the local fixture evidence in [handoff.md](handoff.md).

- [x] 1.4 Add the operator-approved production `hibi-android` registration to the shared Cloud and Home catalog with its exact HTTPS callback, public code + PKCE settings, Hibi audience and scopes, and an empty `hibi-users` group. Validate both overlays against HEAD and check the unchanged pinned issuer image offline for both roles. See [registration and rollout evidence](handoff.md#approved-production-registration). No App Links, membership, or phone acceptance is implied.

## 2. Rust API and Android Client

- [x] 2.1 Add the time service under `app/hibi-backend/` and wire issuer/JWKS trust. Run API tests for RFC 3339 UTC server time, `401` for missing or invalid tokens (including wrong issuer, audience, client, expiry or type), and `403` for missing `hibi.time.read`, with no timestamp in denied responses.
- [x] 2.2 Add native sign-in to `app/hibi-android/` through the system browser, with environment-specific callbacks and no embedded secret. Verify app tests cover successful return, cancellation, invalid response, and clearing an expired app session without accessing the signed-in screen.
- [x] 2.3 Connect the time request and display to the authenticated API, preserving the Glance widget. Verify app tests show the returned UTC instant, do not substitute the device clock on API failure, and preserve the widget's unauthenticated launch behavior.

## 3. Isolated Automated End-to-End Verification

- [x] 3.1 Provide a documented command-line harness that starts real isolated Rust services with two disposable local fixture users, TLS, and disposable signing keys and state on Android 16 / API 36 and Android 17 / API 37. Verify repeatable setup and teardown. Neither the harness nor any automated browser or API test may use production data, endpoints, identities, keys, state, or credentials; no Google access is required.
- [x] 3.2 Drive system-browser username/password entry, callback, code exchange, and protected time retrieval for the fixture member on Android 16 and 17. Assert that the visible UTC value matches the real fixture API response for the request and collect pass/fail results and non-sensitive app screenshots.
- [x] 3.3 Run the valid-password non-member flow on both emulator versions from clean sessions. Verify the issuer denies Hibi and that no successful app session or protected timestamp is shown. Review test output and screenshots for accidental credential, token, or account-data exposure.

  Fresh full-build verification: `app/hibi-android/build/hibi-authenticated/run.mbt5qife/`. Both OS versions passed both real browser scenarios. All four app-window screenshots and the allowlisted outcome report were checked for sensitive content. See [handoff.md](handoff.md#independent-verification-rerun) for the repeat and teardown results.

## 4. Owner-Operated Production Acceptance

The operator confirmed there is no test deployment and approved the use of the existing production setup for one manual smoke. The smoke adds no infrastructure or account grants and requires no teardown. See [the production smoke procedure and evidence](handoff.md#owner-operated-production-smoke).

- [x] 4.1 Confirm the previously approved production prerequisites using rollout evidence: the `auth.calcifer.tech` issuer, only the two existing approved Hibi grants, the Cloud-only `hibi.calcifer.tech` API, and verified App Link association for the actual owner APK.

  Evidence: the backend activation (`b4acc4b`), initially empty registration (`7a087e7`), and scoped grants (`ab71787`, `992e116`) were separately approved and verified. At `130c5ae`, Cloud reconciled the App Link rollout and Home reconciled without Hibi workload, route or association resources. The APK was assembled, linted, signed with a dedicated key, and installed on a Samsung SM-A546B (Android 16 / API 36). Android verified the domain and resolved the bare callback to Hibi without an override. See [association evidence](handoff.md#approved-production-android-association).
- [x] 4.2 After both emulator suites pass, record one owner-operated production smoke on that physical Android 16 phone: interactive sign-in with either already approved account, browser return to Hibi via the verified App Link, and a displayed value from **Get server time**. Do not capture credentials, tokens, account identifiers, or production screenshots.

  Evidence: the owner confirmed successful sign-in and return to Hibi. The first time request showed `Server time unavailable`. On retry, the owner explicitly confirmed that the server time displayed. Acceptance is based on the owner's report, not an independent comparison of the exact timestamp. The cause of the initial failure is unknown.
