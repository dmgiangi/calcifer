# Hibi authenticated end-to-end

## Purpose

Define Hibi's first authenticated interaction between the native Android app, the Rust Authorization Server, and the Hibi Rust API, including how the full path is verified.

## Requirements

### Requirement: Hibi signs in through the system browser

Hibi SHALL use OIDC Authorization Code with `S256` PKCE through the Android system browser, without collecting passwords in the app or embedding a client secret. Before establishing app sign-in it SHALL validate the callback against the pending flow, including `state`, and validate the ID token signature, issuer, audience, validity, and `nonce`. Hibi SHALL request offline access when supported for its client and use only the access token for API requests. The issuer SHALL enforce `hibi-users` membership at authorization, code exchange and renewal, with no implicit admin access. The existing home-screen widget SHALL remain usable without sign-in and continue to open Hibi.

#### Scenario: Hibi member signs in and returns to the app
- **WHEN** a user in `hibi-users` completes the configured browser sign-in and the valid callback returns to Hibi
- **THEN** Hibi SHALL establish an authenticated app session and load the account's memberships through the protected spaces API

#### Scenario: Authenticated user is not a Hibi member
- **WHEN** a user successfully signs in at the Authorization Server but does not belong to `hibi-users`
- **THEN** the issuer SHALL deny Hibi authorization without issuing a Hibi code or tokens, and Hibi SHALL NOT display a successful sign-in or protected space data

#### Scenario: Browser sign-in is canceled or its response is invalid
- **WHEN** an unauthenticated user cancels sign-in or Hibi receives a response that does not match the initiated flow
- **THEN** Hibi SHALL remain signed out and let the user retry without treating the response as a successful sign-in

### Requirement: Hibi has a dedicated isolated OIDC registration and token contract

The Hibi fixture SHALL explicitly register `hibi-android` as a public, secretless client with `authorization_code` and `refresh_token`, exact fixture redirects, mandatory `S256` PKCE, scopes `openid` and `hibi.time.read`, offline access opt-in, and access restricted to the disposable `hibi-users` fixture group. Production SHALL NOT accept fixture callbacks or trust fixture keys.

#### Scenario: Hibi exchanges a code under its test registration
- **WHEN** a permitted Hibi fixture member completes sign-in and the code is redeemed for the configured Hibi client
- **THEN** the issuer SHALL issue a signed access token with the expected issuer, audience `hibi-api`, explicit access-token type, signed client binding `hibi-android`, and granted `hibi.time.read` scope, distinct from the ID token whose audience is `hibi-android`, and SHALL issue a refresh token for approved offline access

### Requirement: Initial production registration grants no Hibi access

The shared Cloud and Home issuer catalog SHALL register `hibi-android` with audience `hibi-api`, the exact callback `https://hibi.calcifer.tech/oauth2/callback`, token endpoint authentication `none`, mandatory `S256` PKCE, scopes `openid` and `hibi.time.read`, and `hibi-users` as its only allowed group. The production registration SHALL NOT include a client secret or fixture callback. The initial registration SHALL declare `hibi-users` without adding members or changing any existing identity and SHALL enable only `authorization_code`. Subsequent Hibi membership grants SHALL be separately approved, scoped to the Hibi group, and SHALL NOT expand privileges to other apps. The approved refresh rollout SHALL add `refresh_token` and offline access opt-in only to the Hibi registration without altering the existing approved memberships.

#### Scenario: An existing identity tries Hibi before membership is granted
- **WHEN** an existing identity successfully authenticates while `hibi-users` has no members
- **THEN** the issuer SHALL deny Hibi authorization without issuing a code or tokens, including for identities in `admin`

### Requirement: Rust API retains protected server time for compatibility

The Hibi Rust API SHALL continue to serve the deprecated `GET /api/v1/time` over HTTPS for compatibility; the Android app SHALL NOT call it. The API SHALL accept only a valid issuer-signed Hibi access token bound to the Hibi client and audience `hibi-api`, within its validity window, and with scope `hibi.time.read`. The API SHALL include the RFC 9745 `Deprecation` response header as a Structured Field Date on successful and denied requests to this endpoint. Deprecation SHALL NOT change the method, token checks, scope, status codes or response bodies.

#### Scenario: A compatibility client receives the API timestamp
- **WHEN** a client requests server time with a valid Hibi access token carrying `hibi.time.read`
- **THEN** the API SHALL return HTTP `200` and the original JSON body containing only the `timestamp` field, formatted as RFC 3339 UTC server time with milliseconds

#### Scenario: API rejects non-Hibi or expired credentials
- **WHEN** the request has no token, a token with an invalid signature, issuer or validity window, an ID token, or an access token for another client or audience
- **THEN** the API SHALL return `401` with `WWW-Authenticate: Bearer` and the original JSON body `{"error":"unauthorized"}` without a timestamp

#### Scenario: API denies a token without time permission
- **WHEN** a valid Hibi access token lacks `hibi.time.read`
- **THEN** the API SHALL return `403` with the original JSON body `{"error":"insufficient_scope"}` without a timestamp

### Requirement: Emulator integration and physical-device acceptance verify protected spaces separately

The change SHALL provide a command-line runnable integration check on Android 16 / API 36 and Android 17 / API 37 emulators using the real Android app, browser sign-in, Rust issuer, and Rust Hibi API. The harness SHALL use isolated services with disposable local username/password accounts, signing keys, and state. No automated harness, browser, or API test SHALL use production endpoints, identities, keys, state, or credentials. Automated sign-in SHALL NOT use Google, personal accounts, or pre-issued tokens. The Android authentication suite SHALL use the protected spaces API for app-facing verification, not Diagnostics or `/api/v1/time`.

After the emulator suite passes and the approved issuer and APK rollout completes, physical-device acceptance SHALL be a manual production smoke on an owner-authorized Android 16 phone using either of the two already approved accounts, the existing `https://auth.calcifer.tech` issuer, and the Cloud-only `https://hibi.calcifer.tech` API and App Link. No additional deployment or change to account grants SHALL be required for the smoke. The installed owner APK SHALL use normal TLS and a verified Android App Link bound to its actual package and signing certificate, without an override, fixture CA, or fixture callback. Production credentials, account identifiers, authorization codes, and tokens SHALL NOT be captured in logs, source control, automation, or evidence.

#### Scenario: Both emulator versions pass the full local-password flow
- **WHEN** the command-line suite runs on each Android version and a permitted fixture user enters its username and password at the Rust issuer
- **THEN** it SHALL verify the browser return, real code exchange, a successful protected spaces API call, and Hibi showing the result of loading the fixture memberships; it SHALL produce a pass/fail result and non-sensitive screenshot evidence

#### Scenario: Both emulator versions restore and coordinate concurrent renewals
- **WHEN** the suite signs in, relaunches Hibi after process death, then lets the access token expire and triggers overlapping protected spaces requests
- **THEN** it SHALL verify silent restoration, exactly one issuer refresh request for the overlapping callers, successful protected spaces API responses, and continued renewal with the replacement credential on both Android versions

#### Scenario: Both emulator versions handle a rejected renewal
- **WHEN** the real fixture issuer no longer accepts the stored refresh session
- **THEN** Hibi SHALL stop trying to renew it and show that interactive sign-in is required, without presenting a successful protected spaces result for the rejected session

#### Scenario: Both emulator versions reject an ineligible local user
- **WHEN** a second local fixture user with valid credentials but without `hibi-users` signs in through the browser on either emulator
- **THEN** the suite SHALL verify that the issuer denies Hibi and that no successful app session or protected space data is shown

#### Scenario: The owner signs in and loads spaces on a physical phone
- **WHEN** after emulator acceptance the owner uses the signed APK on one Android 16 phone and signs in interactively at `https://auth.calcifer.tech` with either already approved account
- **THEN** the browser SHALL return through the verified App Link and Hibi SHALL load the owner's spaces from the protected production API at `https://hibi.calcifer.tech`. Acceptance SHALL record the owner's observed outcome, including any failed attempt and retry, without a production screenshot or private space details.

### Requirement: Android restores and renews a Hibi session without concurrent refreshes

Hibi SHALL persist only the refresh credential in private backup-excluded storage encrypted with a key protected by Android Keystore. Access tokens SHALL remain in memory and SHALL be reusable for protected API requests until expiry. Hibi SHALL obtain a new access token from the configured issuer using the current refresh token on foreground restoration or when the access token expires. There SHALL be at most one in-flight renewal per Android session, with concurrent callers sharing its result. Hibi SHALL durably replace the stored credential before releasing the new access token to those callers. A delayed `401` for a superseded access token SHALL NOT trigger a redundant renewal, and a `403` SHALL NOT cause renewal. Refresh tokens SHALL NOT be sent to Hibi's resource API or recorded in logs, diagnostics or test evidence.

Hibi SHALL keep an unused credential on a known pre-send network failure and SHALL NOT automatically retry a credential that might have been consumed. A definitive issuer rejection, unusable local credential, or unresolved rotation SHALL require fresh interactive sign-in. Signing out SHALL clear local session credentials and prevent any in-flight result from restoring them.

#### Scenario: Process relaunch restores the session
- **WHEN** Android terminates and relaunches Hibi with a usable stored refresh credential
- **THEN** Hibi SHALL renew without opening the browser and allow a protected API request using the new access token

#### Scenario: Concurrent API calls encounter one expired access token
- **WHEN** multiple protected requests concurrently require renewal in the same Android session
- **THEN** Hibi SHALL make one refresh request, save one rotated credential, and let the waiting requests use the same new access token

#### Scenario: Renewal is unresolved or denied
- **WHEN** the previous rotation's outcome is unknown or the issuer definitively rejects the stored refresh token
- **THEN** Hibi SHALL NOT silently resubmit the old credential and SHALL allow a fresh browser sign-in

#### Scenario: User signs out during renewal
- **WHEN** the user signs out before an in-flight renewal can complete
- **THEN** its late result SHALL NOT recreate the local session or repopulate its stored credential

### Requirement: Issuer and Android rollout follow isolated integration acceptance

Production rollout SHALL require successful automated real-service Hibi integration on Android 16 and 17 and issuer regression checks. The issuer release SHALL be verified and promoted as the same immutable digest on Cloud and Home using the established approved delivery workflow. The Hibi refresh opt-in SHALL be active and verified on both issuer roles before the approved signed APK update is delivered through the existing device channel. The Hibi API authorization, production membership and verified App Link SHALL remain unchanged. The release SHALL document compatible rollback for both the issuer and the APK and an owner-operated production smoke without tokens or credentials in evidence.

#### Scenario: Either emulator or the issuer check fails
- **WHEN** the candidate fails an automated acceptance gate
- **THEN** the issuer promotion and Android APK rollout for this feature SHALL NOT proceed

#### Scenario: Production signs in and restores without a browser
- **WHEN** the operator-approved rollout has completed and the owner signs in once with an approved account on the updated APK and then relaunches it after process termination
- **THEN** Hibi SHALL restore the session without another browser sign-in and reload memberships from the protected spaces API

#### Scenario: Issuer rollback removes refresh support
- **WHEN** an approved rollback restores the prior code-only issuer registration and version
- **THEN** the Android app SHALL allow normal browser sign-in without refresh, without a repeated refresh-error loop
