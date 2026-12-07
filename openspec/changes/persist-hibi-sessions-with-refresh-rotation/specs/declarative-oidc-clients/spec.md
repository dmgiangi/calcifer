# Spec Delta

## ADDED Requirements

### Requirement: Opted-in native refresh tokens are single-use and scoped to one session

The Rust Authorization Server SHALL issue a refresh credential only after the code exchange for a public native client explicitly configured for `refresh_token` and a request whose offline access was approved. It SHALL bind the refresh session to the registered client, trusted principal and authentication provenance, and original resource grants. Each renewal SHALL recheck current interactive client policy, SHALL NOT expand those grants, and SHALL issue a new short-lived access token and a new refresh token only after atomically consuming the previous refresh token. The issuer SHALL enforce bounded idle and absolute refresh-session lifetimes. A successful rotation SHALL NOT extend the absolute lifetime. An access token or ID token SHALL NOT be accepted as a refresh credential.

The issuer SHALL retain sufficient information to detect verified reuse of a consumed refresh token while its session can still renew. On reuse it SHALL reject the request with `invalid_grant` and revoke all further renewals for that session, including the current successor; there SHALL be no reuse grace window. The issuer SHALL NOT revoke a separate session as a result of that replay. An unknown token or wrong client SHALL NOT change existing sessions. Neither rejection nor revocation SHALL invalidate already-issued self-contained access JWTs before their expiry.

#### Scenario: Enabled client renews a session
- **WHEN** an eligible user redeems a valid code with approved offline access for a refresh-enabled client and later presents the current refresh token for that client
- **THEN** the issuer SHALL return a new access token with the existing client and resource bindings and a replacement refresh token, and SHALL make the previous refresh token unusable

#### Scenario: Concurrent redeemers present the same current token
- **WHEN** two requests for the same client try to redeem the same valid refresh token concurrently
- **THEN** at most one SHALL receive tokens, and detection of the consumed token in the other request SHALL revoke the refresh session so that the issued successor cannot renew it

#### Scenario: An older token is replayed after multiple rotations
- **WHEN** a consumed refresh token from an earlier rotation is resubmitted for its registered client while that session is still renewable
- **THEN** the issuer SHALL return `invalid_grant` and reject later attempts using the session's current refresh token, without affecting separate sessions for the same user

#### Scenario: Renewal is not authorized
- **WHEN** the session has expired, the request submits an invalid or wrong-client credential, or the user no longer satisfies the configured interactive policy
- **THEN** the issuer SHALL deny renewal without issuing tokens or affecting unrelated sessions

#### Scenario: Client does not opt in
- **WHEN** a code is exchanged for a client without refresh enabled or for an authorization without approved offline access
- **THEN** the issuer SHALL issue no refresh token and SHALL preserve the existing code exchange response contract

## MODIFIED Requirements

### Requirement: Explicit public native authorization-code clients

The Rust Authorization Server SHALL support declarative native client registration with token endpoint authentication method `none`. A public client SHALL have a client ID, one or more explicit redirect URIs, no client secret, and the authorization-code grant; it SHALL NOT enable another grant except explicitly opting into `refresh_token` together with `authorization_code`. The issuer SHALL advertise the supported `none` authentication method in discovery, advertise refresh when enabled, require PKCE with `S256` for each public-client authorization, and bind each code to the registered client, exact redirect URI, and PKCE challenge. Redemption SHALL enforce those bindings and consume the code at most once. The issuer SHALL enforce the same configured interactive identity policy as for confidential clients at authorization and recheck it at code exchange. Existing confidential and machine clients SHALL retain their configured authentication, grant requirements, and token contracts.

#### Scenario: Registered native client exchanges a code without a secret
- **WHEN** a registered public native client completes browser authorization at an exact registered redirect URI with `S256` PKCE and sends the matching client ID, redirect URI, and verifier to the token endpoint without a client secret
- **THEN** the server SHALL issue only tokens and scopes authorized for that client and user; the access token SHALL be issuer-signed with explicit type `at+jwt`, the configured resource audience, a signed `client_id` binding and the granted scopes, and the ID token for an OIDC request SHALL remain distinct with the client as its audience

#### Scenario: Public client cannot bypass interactive identity policy
- **WHEN** a user cannot satisfy the configured interactive identity policy at authorization, or the trusted identity or authentication provenance no longer satisfies the policy at code exchange
- **THEN** the server SHALL deny issuance of the code or tokens at the respective step

#### Scenario: Public-client authorization or redemption is invalid
- **WHEN** a public-client flow omits `S256` PKCE, fails the client, redirect, or verifier binding, attempts to reuse a redeemed code, or requests the client-credentials grant
- **THEN** the server SHALL reject the request without issuing tokens

#### Scenario: Public client configuration violates native-client constraints
- **WHEN** a public native client definition supplies a secret, omits an explicit redirect URI, disables required PKCE, omits authorization code, or enables a grant other than authorization code and explicitly opted-in refresh
- **THEN** startup validation SHALL fail

#### Scenario: Confidential client cannot fall back to public authentication
- **WHEN** a confidential client omits its required client authentication or requests public-client treatment
- **THEN** the server SHALL deny the exchange without changing that client's registration or otherwise relaxing confidential authentication
