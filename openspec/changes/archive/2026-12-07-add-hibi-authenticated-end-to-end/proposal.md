# Proposal

## Why

The static Hibi prototype can verify Android packaging and launcher behavior, but it does not prove that a user can sign in and receive protected data from a Rust service. A minimal vertical slice gives us a real, repeatable integration test before adding product data or changing the widget.

## What Changes

- Extend the native Hibi app with sign-in through the Android system browser and a screen that retrieves and displays the UTC time returned by the Hibi Rust API.
- Consume generic Rust native public-client support from `release-rust-native-oidc-support`. Register Hibi in isolated fixtures for Authorization Code with PKCE and no client secret, restricted to the `hibi-users` catalog group.
- Stage the operator-approved `hibi-android` production registration in the issuer catalog shared by Cloud and Home, with only `https://hibi.calcifer.tech/oauth2/callback` and an initially empty `hibi-users` group. Treat the two subsequent production membership approvals and the Cloud-only backend and Android association rollouts as separate, scoped changes.
- Add a protected read-only `GET /api/v1/time` endpoint. The API independently validates the access token for the Hibi audience and the `hibi.time.read` permission before returning server time.
- Run real browser-based username/password integration tests on Android 16 (API 36) and Android 17 (API 37) emulators against isolated Rust Authorization Server and Hibi API instances. Use disposable local accounts, signing keys, and state; no automated harness, browser, or API test uses production endpoints, identities, or credentials.
- After the emulator tests pass, accept the device flow through one owner-operated production smoke on a physical Android 16 phone: use the existing issuer at `https://auth.calcifer.tech`, the Cloud-only API and verified APK App Link at `https://hibi.calcifer.tech`, and either already approved account. The owner enters credentials only in the issuer's browser flow. Record only the non-sensitive outcome; no credentials, tokens, or account identifiers in logs or evidence.
- Keep the existing Glance widget unchanged. Product data, background refresh, Play distribution, a separate phone-test deployment, and any further provisioning, account grants, or general issuer cutover are out of scope.

## Capabilities

### New Capabilities

- `hibi-authenticated-end-to-end`: Native sign-in, an authenticated Hibi Rust time endpoint, and automated and manual acceptance coverage.

### Modified Capabilities

None. `release-rust-native-oidc-support` owns the generic `declarative-oidc-clients` delta and standalone issuer verification.

## Impact

Changes affect `app/hibi-android/`, `app/hibi-backend/`, the shared authorization-server client catalog, the Cloud-only Hibi deployment, and Hibi-specific verification. Android builds on `add-android-hello-world-widget`; Hibi uses the interactive Rust issuer, the archived per-user credential model, and public-client support owned by `release-rust-native-oidc-support`. Local verification needs no live rollout. The production smoke uses the previously approved registration, account grants, backend, and Android association as deployed; it does not authorize changing them. Home shares the issuer catalog but has no Hibi workload, route, or association resources. The operator confirmed there is no separate phone-test deployment. See [handoff.md](handoff.md) for the rollout history and owner-reported smoke outcome.
