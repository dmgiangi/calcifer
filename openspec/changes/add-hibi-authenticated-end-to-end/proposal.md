# Proposal

## Why

The static Hibi prototype can verify Android packaging and launcher behavior, but it does not prove that a user can sign in and receive protected data from a Rust service. A minimal vertical slice gives us a real, repeatable integration test before adding product data or changing the widget.

## What Changes

- Extend the native Hibi app with sign-in through the Android system browser and a screen that retrieves and displays the UTC time returned by the Hibi Rust API.
- Enable explicitly registered native public clients in the Rust Authorization Server. Register Hibi for Authorization Code with PKCE and no client secret, restricted to the `hibi-users` catalog group.
- Add a protected read-only `GET /api/v1/time` endpoint. The API independently validates the access token for the Hibi audience and the `hibi.time.read` permission before returning server time.
- Run real browser-based username/password integration tests on Android 16 and 17 emulators against isolated Rust Authorization Server and Hibi API instances. Use disposable local test accounts, not Google, production identities, or pre-issued tokens.
- After the emulator tests pass, manually repeat the flow on one owner-authorized Android 16 phone using either of the two user-approved household accounts, against a reachable test deployment. The owner supplies credentials interactively; neither household account is used by unattended tests.
- Keep the existing Glance widget unchanged. Product data, background refresh, Play distribution, and rollout to the canonical production issuer are out of scope.

## Capabilities

### New Capabilities

- `hibi-authenticated-end-to-end`: Native sign-in, an authenticated Hibi Rust time endpoint, and automated and manual acceptance coverage.

### Modified Capabilities

- `declarative-oidc-clients`: Add explicit public native client registration and mandatory PKCE without changing confidential or machine clients.

## Impact

Changes affect `app/hibi-android/`, the new `app/hibi-backend/` Rust service, the Rust Authorization Server, and test setup and documentation. The Android app builds on `add-android-hello-world-widget`; the test issuer builds on the interactive Rust implementation from `migrate-authorization-server-to-rust` and the per-user credential model from `add-multi-user-local-authentication`. Automated verification does not require a live issuer cutover. Any test deployment or household account binding is separate from production and requires explicit approval.
