# Hibi authenticated end-to-end

## Purpose

Define Hibi's first authenticated interaction between the native Android app, the Rust Authorization Server, and the Hibi Rust API, including how the full path is verified.

## Requirements

### Requirement: Hibi signs in through the system browser

Hibi SHALL use OIDC Authorization Code with `S256` PKCE through the Android system browser, without collecting passwords in the app or embedding a client secret. Before establishing app sign-in it SHALL validate the callback against the pending flow, including `state`, and validate the ID token signature, issuer, audience, validity, and `nonce`. Hibi SHALL keep tokens in memory and use only the access token for API requests. The issuer SHALL enforce `hibi-users` membership at both authorization and code exchange, with no implicit admin access. The existing home-screen widget SHALL remain usable without sign-in and continue to open Hibi.

#### Scenario: Hibi member signs in and returns to the app
- **WHEN** a user in `hibi-users` completes the configured browser sign-in and the valid callback returns to Hibi
- **THEN** Hibi SHALL establish an authenticated app session and allow the user to request the server time

#### Scenario: Authenticated user is not a Hibi member
- **WHEN** a user successfully signs in at the Authorization Server but does not belong to `hibi-users`
- **THEN** the issuer SHALL deny Hibi authorization without issuing a Hibi code or tokens, and Hibi SHALL NOT display a successful sign-in or a protected timestamp

#### Scenario: Browser sign-in is canceled or its response is invalid
- **WHEN** an unauthenticated user cancels sign-in or Hibi receives a response that does not match the initiated flow
- **THEN** Hibi SHALL remain signed out and let the user retry without treating the response as a successful sign-in

### Requirement: Hibi has a dedicated isolated OIDC registration and token contract

The Hibi fixture SHALL explicitly register `hibi-android` as a public, secretless authorization-code client with exact fixture redirects, mandatory `S256` PKCE, scopes `openid` and `hibi.time.read`, and access restricted to the disposable `hibi-users` fixture group. Production SHALL NOT accept fixture callbacks or trust fixture keys.

#### Scenario: Hibi exchanges a code under its test registration
- **WHEN** a permitted Hibi fixture member completes sign-in and the code is redeemed for the configured Hibi client
- **THEN** the issuer SHALL issue a signed access token with the expected issuer, audience `hibi-api`, explicit access-token type, signed client binding `hibi-android`, and granted `hibi.time.read` scope, distinct from the ID token whose audience is `hibi-android`

### Requirement: Initial production registration grants no Hibi access

The shared Cloud and Home issuer catalog SHALL register `hibi-android` with audience `hibi-api`, the exact callback `https://hibi.calcifer.tech/oauth2/callback`, only `authorization_code`, token endpoint authentication `none`, mandatory `S256` PKCE, scopes `openid` and `hibi.time.read`, and `hibi-users` as its only allowed group. The production registration SHALL NOT include a client secret or fixture callback. The initial registration SHALL declare `hibi-users` without adding members or changing any existing identity. Subsequent Hibi membership grants SHALL be separately approved, scoped to the Hibi group, and SHALL NOT expand privileges to other apps.

#### Scenario: An existing identity tries Hibi before membership is granted
- **WHEN** an existing identity successfully authenticates while `hibi-users` has no members
- **THEN** the issuer SHALL deny Hibi authorization without issuing a Hibi code or tokens, including for identities in `admin`

### Requirement: Rust API protects and returns server time

The Hibi Rust API SHALL serve `GET /api/v1/time` over HTTPS at the client-facing endpoint. It SHALL accept only a valid issuer-signed Hibi access token bound to the Hibi client and audience `hibi-api`, within its validity window, and with scope `hibi.time.read`. The accepted response SHALL return HTTP `200` and a JSON `timestamp` field containing RFC 3339 UTC server time. Missing or invalid access tokens SHALL return `401`; an otherwise valid Hibi access token missing the required scope SHALL return `403`. Neither denial SHALL return a timestamp.

#### Scenario: App displays the API timestamp
- **WHEN** Hibi requests server time with a valid Hibi access token carrying `hibi.time.read`
- **THEN** the API SHALL return the UTC timestamp and Hibi SHALL display the received instant rather than substituting the Android device clock

#### Scenario: API rejects non-Hibi or expired credentials
- **WHEN** the request has no token, a token with an invalid signature, issuer or validity window, an ID token, or an access token for another client or audience
- **THEN** the API SHALL return `401` without a timestamp

#### Scenario: API denies a token without time permission
- **WHEN** a valid Hibi access token lacks `hibi.time.read`
- **THEN** the API SHALL return `403` without a timestamp

### Requirement: Emulator integration and physical-device acceptance are distinct

The change SHALL provide a command-line runnable integration check on Android 16 / API 36 and Android 17 / API 37 emulators using the real Android app, browser sign-in, Rust issuer, and Rust Hibi API. The harness SHALL use isolated services with disposable local username/password accounts, signing keys, and state. No automated harness, browser, or API test SHALL use production endpoints, identities, keys, state, or credentials. Automated sign-in SHALL NOT use Google, personal accounts, or pre-issued tokens.

After the emulator suite passes, physical-device acceptance SHALL be one manual production smoke on an owner-authorized Android 16 phone using either of the two already approved accounts, the existing `https://auth.calcifer.tech` issuer, and the Cloud-only `https://hibi.calcifer.tech` API and App Link. No additional deployment or change to account grants SHALL be required for the smoke. The installed owner APK SHALL use normal TLS and a verified Android App Link bound to its actual package and signing certificate, without an override, fixture CA, or fixture callback. Production credentials, account identifiers, authorization codes, and tokens SHALL NOT be captured in logs, source control, automation, or evidence.

#### Scenario: Both emulator versions pass the full local-password flow
- **WHEN** the command-line suite runs on each Android version and a permitted fixture user enters its username and password at the Rust issuer
- **THEN** it SHALL verify the browser return, real code exchange, and a successful protected API call whose timestamp is displayed in Hibi, and produce a pass/fail result and non-sensitive screenshot evidence

#### Scenario: Both emulator versions reject an ineligible local user
- **WHEN** a second local fixture user with valid credentials but without `hibi-users` signs in through the browser on either emulator
- **THEN** the suite SHALL verify that Hibi receives no authorization and shows no protected timestamp

#### Scenario: The owner signs in and views server time on a physical phone
- **WHEN** after emulator acceptance the owner uses the signed APK on one Android 16 phone and signs in interactively at `https://auth.calcifer.tech` with either already approved account
- **THEN** the browser SHALL return through the verified App Link, and selecting **Get server time** SHALL display the UTC value from the protected production API at `https://hibi.calcifer.tech`. Acceptance SHALL record the owner's observed outcome, including any failed attempt and retry, without a production screenshot or independent timestamp comparison.
