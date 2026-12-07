# Proposal

## Why

Hibi's authenticated Android flow works, but losing the app process or reaching access-token expiry forces another browser sign-in. Hibi needs a persistent device session without allowing a refresh credential to be redeemed twice or concurrent app requests to trigger its replay protection.

## What Changes

- Implement opt-in OAuth refresh support in the Rust Authorization Server and enable it only for `hibi-android` in the shared catalog. Keep browser sign-in, PKCE, and the existing Hibi API access-token contract.
- Issue one-time refresh tokens. Rotate them atomically on use, recheck Hibi membership, and revoke the current refresh token and all future renewals for the same login session when reuse of a consumed token is detected. Other sessions and already issued JWTs are unaffected.
- Implement Android foreground session restoration and renewal. Keep access tokens in memory, persist only the refresh credential in private storage protected by Android Keystore, and have concurrent requests share one renewal. An access token is reusable until expiry; it is replaced at renewal, not after every API call.
- Extend the automatic, command-line browser-to-API integration suite on **Android 16 (API 36)** and **Android 17 (API 37)** using isolated real services. Gate production rollout on both suites and Rust issuer regression checks.
- Roll out the verified immutable issuer release to Cloud and Home through the existing approved delivery workflow; then roll out a signed Android APK update to the authorized device through the existing owner-operated channel. Verify production renewal without automated production credentials or token capture and document rollback of both components.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `declarative-oidc-clients`: Allow explicitly opted-in native refresh, enforce client and identity bindings, and specify atomic rotation and reuse revocation.
- `resilient-authorization-state`: Apply Redis authority, generation fencing, and failure semantics to persistent refresh sessions and consumed-token markers.
- `hibi-authenticated-end-to-end`: Persist and restore Android sessions, opt in Hibi, extend emulator acceptance, and gate issuer and APK rollout.

## Impact

Affects `authorization-server/`, the shared issuer catalog and both issuer image pins, `app/hibi-android/` and its integration harness, and release evidence. `app/hibi-backend/` remains the unmodified protected resource and is exercised end to end; its Cloud-only deployment, App Link, groups, and account grants do not change. No Play distribution, scheduled background refresh, global browser logout, or immediate revocation of already issued access JWTs is included. Artifact approval does not authorize production changes by itself.
