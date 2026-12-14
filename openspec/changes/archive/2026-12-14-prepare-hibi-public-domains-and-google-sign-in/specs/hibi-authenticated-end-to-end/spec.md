# Spec Delta

## ADDED Requirements

### Requirement: Android signs in directly with Google and receives a Hibi session

Google SHALL be the sole production sign-in provider for Hibi. Only the sign-in boundary SHALL accept a Google ID token. Before issuing a Hibi session the backend SHALL validate the signature against trusted rotating Google keys, canonical issuer, intended audience, validity, nonempty subject and matching unexpired single-use server challenge, and SHALL enforce Hibi admission. Hibi SHALL NOT request Google service permissions, store Google credentials, collect passwords, or embed a confidential client secret. The widget SHALL still open Hibi without sign-in.

#### Scenario: An approved user signs in with Google
- **WHEN** the user chooses a Google account and the resulting assertion passes validation and admission
- **THEN** Hibi issues its own session and the app loads the user's memberships through the protected spaces API

#### Scenario: A new user registers through normal Android sign-in
- **WHEN** signup is enabled and a user with no existing Google binding completes verified Google sign-in
- **THEN** Hibi creates a fresh account without an activation code and Android stores only the issued Hibi refresh credential as usual
- **AND** the public Android sign-in screen offers Google sign-in without any activation-code action or form

#### Scenario: Sign-in is canceled, invalid, replayed or not admitted
- **WHEN** the user cancels, presents an invalid or reused assertion, or the Google subject cannot be admitted under the active signup policy
- **THEN** no Hibi session or protected data is returned and the app remains able to retry interactively

#### Scenario: A provider token is presented to a Hibi resource endpoint
- **WHEN** a request uses a Google ID token, a Google access token or a retired Calcifer token as the resource credential after cutover
- **THEN** the resource API rejects the request without accepting it as a Hibi session

### Requirement: Hibi verifies isolated sign-in and real owner registration separately

Automated command-line acceptance SHALL cover Android 16 and 17 with the real Hibi app, Hibi API and disposable database, using synthetic Google-shaped assertions and isolated verification keys. It SHALL NOT use Google production sign-in, personal accounts, live endpoints or live credentials. A separately approved manual smoke on the authorized owner phone SHALL verify actual Google sign-in, protected spaces and the catalog from the canonical API over normal TLS. Acceptance SHALL NOT record private data, credentials, or account identifiers.

#### Scenario: Both emulator versions exercise the authenticated path
- **WHEN** the isolated suite simulates an approved sign-in on each emulator
- **THEN** it verifies session establishment, protected spaces and Shopping, denial for an unapproved identity, restoration after process death and one coordinated renewal under overlapping requests

#### Scenario: The owner verifies the signed release on the Galaxy A54
- **WHEN** the owner registers a fresh account by signing in with Google on the approved APK
- **THEN** Hibi loads the new account without inherited memberships or carts, restores its session without a Calcifer browser login, and revalidates the catalog from `api.hibi.calcifer.tech`

### Requirement: Hibi rollout requires isolated acceptance and verified owner sign-in

The team SHALL pass isolated backend and Android 16/17 acceptance, rehearse fresh registration and recovery with disposable data, and obtain explicit production approval before the Hibi cutover or owner-device update. The cutover SHALL preserve the independent Calcifer Authorization Server and its non-Hibi clients. Final acceptance SHALL remove Hibi's legacy client registration, token trust and old API routes after fresh owner sign-in and canonical routes have been verified. The team SHALL leave legacy data intact, document rollback boundaries and SHALL NOT assume a database downgrade or public Play distribution.

#### Scenario: Any pre-cutover acceptance gate fails
- **WHEN** verification fails or fresh owner sign-in is not verified
- **THEN** the Hibi legacy routes and client are not withdrawn and rollout is paused

#### Scenario: The final deployment runs without Calcifer for Hibi
- **WHEN** the owner signs in and relaunches the updated app after cutover
- **THEN** direct Google sign-in and Hibi session renewal work independently of Calcifer, and Homepage's existing issuer still serves its own login

## MODIFIED Requirements

### Requirement: Rust API retains protected server time for compatibility

The Hibi API SHALL continue to serve deprecated `GET /api/v1/time` on the canonical API origin; Android SHALL NOT call it. The API SHALL require a valid Hibi access credential explicitly granted `hibi.time.read`. It SHALL preserve its existing `Deprecation` header, success body and denial contracts. Provider tokens SHALL NOT be accepted as resource API credentials after cutover.

#### Scenario: A compatibility client receives the API timestamp
- **WHEN** a client requests server time with a valid Hibi access credential carrying `hibi.time.read`
- **THEN** the API returns `200` with the original JSON body containing only the UTC RFC 3339 `timestamp` with milliseconds

#### Scenario: API rejects non-Hibi or expired credentials
- **WHEN** no access credential is presented or the credential is invalid, expired or from a provider
- **THEN** the API returns `401` with `WWW-Authenticate: Bearer` and `{"error":"unauthorized"}` without a timestamp

#### Scenario: API denies a token without time permission
- **WHEN** a valid Hibi access credential lacks `hibi.time.read`
- **THEN** the API returns `403` and `{"error":"insufficient_scope"}` without a timestamp

### Requirement: Android restores and renews a Hibi session without concurrent refreshes

Android SHALL persist only the Hibi refresh credential in private backup-excluded storage encrypted with an Android Keystore-protected key. The Hibi access credential SHALL remain in memory and be used for protected API requests until expiry. Renewal SHALL use only the Hibi session endpoint and SHALL rotate the refresh credential. Concurrent callers SHALL share one renewal and the replacement refresh credential SHALL be saved before the access credential is released. A delayed `401` from a superseded access credential SHALL NOT cause redundant renewal, and a `403` SHALL NOT cause renewal. Token classes SHALL be kept separate and no credential SHALL appear in evidence or logs.

A credential known not to have reached the server SHALL be retained; one that may have been consumed SHALL NOT be silently retried. Unresolved or definitively rejected renewal SHALL require fresh Google sign-in. Sign-out SHALL clear local credentials, prevent late responses from restoring them, and revoke the Hibi session when the server is reachable. The new APK SHALL use only its own application storage. It SHALL NOT import, copy or send the legacy app's persisted Calcifer refresh credentials to Google or Hibi.

#### Scenario: Process relaunch restores the session
- **WHEN** Android relaunches with a usable Hibi refresh credential
- **THEN** it renews with Hibi, without reopening Google sign-in, and a protected API request succeeds

#### Scenario: Concurrent API calls encounter one expired access token
- **WHEN** overlapping requests require renewal
- **THEN** one rotation supplies the same new access credential to waiting callers after durable replacement of the refresh credential

#### Scenario: Renewal is unresolved or denied
- **WHEN** the previous rotation outcome is unknown or Hibi rejects the credential
- **THEN** Android does not silently resubmit it and offers interactive Google sign-in

#### Scenario: User signs out during renewal
- **WHEN** sign-out occurs before renewal completes
- **THEN** a late result cannot recreate the session or repopulate stored credentials

## REMOVED Requirements

### Requirement: Emulator integration and physical-device acceptance verify protected spaces separately

**Reason**: Hibi no longer uses the Calcifer browser or local-password issuer for regular sign-in.
**Migration**: Cover session and protected-resource behavior with synthetic assertions on both emulator versions, and verify the Google provider and fresh owner sign-in manually on an approved phone.

### Requirement: Issuer and Android rollout follow isolated integration acceptance

**Reason**: Hibi does not promote a new shared issuer release as part of normal sign-in after migration.
**Migration**: Gate the Hibi API and APK cutover on isolated tests and verified owner sign-in; verify the unchanged Homepage authentication separately.

### Requirement: Hibi signs in through the system browser

**Reason**: Credential Manager handles Google authentication without a Calcifer browser callback.
**Migration**: Verify fresh owner sign-in before cutover, remove the legacy callback from release, and use Google sign-in for fresh Hibi sessions.

### Requirement: Hibi has a dedicated isolated OIDC registration and token contract

**Reason**: The automated sign-in fixture supplies synthetic Google-shaped assertions to the real Hibi session boundary; it does not require a Calcifer Hibi client.
**Migration**: Keep legacy trust isolated to the bounded migration rehearsal and exercise the new contract in disposable tests.

### Requirement: Initial production registration grants no Hibi access

**Reason**: Hibi is no longer a Calcifer Authorization Server client after cutover.
**Migration**: Hibi itself enforces the Google signup policy. Retire only Hibi-specific issuer registration and grants that no other client uses.
