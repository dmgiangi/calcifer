# Spec Delta

## Purpose

Define Hibi's first authenticated interaction between the native Android app, the Rust Authorization Server, and the Hibi Rust API, including how the full path is verified.

## ADDED Requirements

### Requirement: Hibi signs in through the system browser

Hibi SHALL use OIDC Authorization Code with `S256` PKCE through the Android system browser, without collecting passwords in the app or embedding a client secret. It SHALL validate the returned authorization response against the flow it initiated before establishing app sign-in. The issuer SHALL authorize the Hibi client only for eligible identities in `hibi-users`. The existing home-screen widget SHALL remain usable without sign-in and continue to open Hibi.

#### Scenario: Hibi member signs in and returns to the app
- **WHEN** a user in `hibi-users` completes the configured browser sign-in and the valid callback returns to Hibi
- **THEN** Hibi SHALL establish an authenticated app session and allow the user to request the server time

#### Scenario: Authenticated user is not a Hibi member
- **WHEN** a user successfully signs in at the Authorization Server but does not belong to `hibi-users`
- **THEN** the issuer SHALL deny Hibi authorization without issuing a Hibi code or tokens, and Hibi SHALL NOT display a successful sign-in or a protected timestamp

#### Scenario: Browser sign-in is canceled or its response is invalid
- **WHEN** an unauthenticated user cancels sign-in or Hibi receives a response that does not match the initiated flow
- **THEN** Hibi SHALL remain signed out and let the user retry without treating the response as a successful sign-in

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

The change SHALL provide a command-line runnable integration check on both Android 16 and 17 emulators using the real Android app, browser sign-in, Rust issuer, and Rust Hibi API in an isolated environment. Automated sign-in SHALL use disposable local username/password accounts and SHALL NOT require Google, personal accounts, a production issuer, or pre-issued tokens. After the automated suite passes, acceptance SHALL include a manual check on one owner-authorized physical Android 16 phone with either of the two approved household test identities against a reachable test deployment. Household credentials SHALL remain outside source control, test artifacts, and automation.

#### Scenario: Both emulator versions pass the full local-password flow
- **WHEN** the command-line suite runs on each Android version and a permitted fixture user enters its username and password at the Rust issuer
- **THEN** it SHALL verify the browser return, real code exchange, and a successful protected API call whose timestamp is displayed in Hibi, and produce a pass/fail result and non-sensitive screenshot evidence

#### Scenario: Both emulator versions reject an ineligible local user
- **WHEN** a second local fixture user with valid credentials but without `hibi-users` signs in through the browser on either emulator
- **THEN** the suite SHALL verify that Hibi receives no authorization and shows no protected timestamp

#### Scenario: An approved household user signs in on a physical phone
- **WHEN** after emulator acceptance the owner installs Hibi on one Android 16 phone and one of the two approved users completes the real interactive sign-in against the reachable test issuer
- **THEN** the browser SHALL return through the verified Android App Link and Hibi SHALL show the UTC value fetched from the real Rust API; the check record SHALL contain no household credentials, tokens, or account identifiers
