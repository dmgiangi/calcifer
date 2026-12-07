# Declarative OIDC clients

## Purpose

Define declarative loading of OAuth 2.1 and OIDC client definitions from external YAML configuration in the Authorization Server, separating client configuration from Java code and secrets.

## Requirements

### Requirement: External client definitions
The Authorization Server SHALL load OAuth/OIDC client definitions from an externally mounted Spring YAML configuration under `identity.clients`, in addition to supporting the existing configured clients during migration.

#### Scenario: Homepage client is declared in YAML
- **WHEN** a valid Homepage client definition is mounted before startup
- **THEN** the Authorization Server registers the client without a Java code change or image rebuild

#### Scenario: Configuration is reloaded through rollout
- **WHEN** the client ConfigMap or referenced Secret changes
- **THEN** the Authorization Server restarts through a controlled rollout and activates the new client definition

### Requirement: Secret separation
The system SHALL allow client secrets in externally supplied environment variables or Kubernetes Secrets referenced by placeholders, while keeping non-secret client metadata in ConfigMap YAML.

#### Scenario: Secret is resolved at startup
- **WHEN** a YAML client definition contains a secret placeholder and the corresponding environment variable is present
- **THEN** the resulting RegisteredClient uses the resolved secret

#### Scenario: Secret is missing
- **WHEN** a required client secret cannot be resolved
- **THEN** startup validation fails rather than registering a client with an empty or literal placeholder secret

### Requirement: Generic client registration
The Authorization Server SHALL translate each declarative client definition into a RegisteredClient including client ID, authentication method, grant types, redirect URIs, scopes, PKCE requirement, audience and token TTL where configured.

#### Scenario: Authorization-code client
- **WHEN** a client declares authorization-code grant, redirect URI, OIDC scopes and PKCE
- **THEN** the repository exposes an authorization-code client with those exact properties

#### Scenario: Client-credentials client
- **WHEN** a client declares client-credentials grant and no browser callback
- **THEN** the repository exposes a machine client without authorization-code behavior

### Requirement: Backward-compatible token claims
The Authorization Server SHALL preserve existing Grafana client behavior while resolving configurable token audience and client identity from the declarative definition when available.

#### Scenario: Existing Grafana browser client
- **WHEN** the Grafana browser client authenticates interactively
- **THEN** its subject, role and audience claims remain compatible with the current integration

#### Scenario: New Homepage client receives tokens
- **WHEN** Homepage completes an OIDC flow
- **THEN** issued tokens use the configured Homepage audience and the existing identity claims needed by OIDC user information

### Requirement: Interactive client access can be restricted by configured groups
An interactive OIDC client SHALL be configurable with permitted catalog groups, canonical subjects, and a required authentication method. Where groups are configured, a user SHALL belong to at least one permitted group; where subjects are configured, the user's canonical subject SHALL be in the allowlist; and the trusted authentication method SHALL match when one is required. If neither a group nor subject restriction is configured, the existing administrator-only default SHALL apply. Unknown subject or method references SHALL fail startup validation. Interactive policy SHALL be enforced when authorization is requested and rechecked against trusted identity and authentication provenance before a code is exchanged or a token is issued. Missing or insufficient restored identity data SHALL fail closed. Client-credentials authorization SHALL remain independent of interactive participant policy.

#### Scenario: Client admits a configured group
- **WHEN** an authenticated user belongs to a group permitted by an interactive client and satisfies its other configured identity restrictions
- **THEN** the user SHALL be eligible to authorize that client subject to its registered OIDC requirements

#### Scenario: User has no permitted group
- **WHEN** a client configures permitted groups and the authenticated user's trusted catalog membership includes none of them
- **THEN** the Authorization Server SHALL deny authorization without issuing a code or token

#### Scenario: Client restricts canonical subjects
- **WHEN** an interactive client permits a configured canonical subject and the authenticated user has that subject
- **THEN** the user SHALL be eligible only for that client and only when any other configured group and authentication-method restrictions are also satisfied

#### Scenario: User subject or authentication method is not permitted
- **WHEN** an authenticated user has a subject outside the configured allowlist or authenticates through a method other than the one required by the client
- **THEN** the Authorization Server SHALL deny authorization and SHALL NOT issue a code or token

#### Scenario: Client requires a fresh authentication method
- **WHEN** an otherwise eligible user has a session authenticated by a method that does not satisfy the client's required method
- **THEN** the Authorization Server SHALL require the configured authentication method before issuing an authorization code

#### Scenario: Policy references an unknown subject or method
- **WHEN** client configuration references an unknown canonical subject or unsupported authentication method
- **THEN** startup validation SHALL fail rather than ignore the restriction

#### Scenario: Existing client has no group policy
- **WHEN** an existing interactive client is loaded without an explicit group or subject restriction
- **THEN** only a user assigned to the existing `admin` group SHALL be eligible to authorize it

#### Scenario: Restored session lacks trusted policy data
- **WHEN** a code is exchanged using a restored session whose identity or authentication provenance cannot satisfy the current client policy
- **THEN** the Authorization Server SHALL deny the exchange without issuing a token

#### Scenario: Machine client uses client credentials
- **WHEN** a configured client completes valid client-credentials authentication
- **THEN** its existing service subject, audience, scopes, and service-role contract SHALL remain unchanged by interactive client policy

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
