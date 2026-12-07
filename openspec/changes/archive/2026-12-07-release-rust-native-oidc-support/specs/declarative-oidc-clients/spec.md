# Spec Delta

## ADDED Requirements

### Requirement: Explicit public native authorization-code clients

The Rust Authorization Server SHALL support declarative native client registration with token endpoint authentication method `none`. A public client SHALL have a client ID, one or more explicit redirect URIs, no client secret, and only the authorization-code grant. The issuer SHALL advertise the supported `none` authentication method in discovery, require PKCE with `S256` for each public-client authorization, and bind each code to the registered client, exact redirect URI, and PKCE challenge. Redemption SHALL enforce those bindings and consume the code at most once. The issuer SHALL enforce the same configured interactive identity policy as for confidential clients at authorization and recheck it at code exchange. Existing confidential and machine clients SHALL retain their configured authentication, grant requirements, and token contracts.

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
- **WHEN** a public native client definition supplies a secret, omits an explicit redirect URI, disables required PKCE, or enables a grant other than authorization code
- **THEN** startup validation SHALL fail

#### Scenario: Confidential client cannot fall back to public authentication
- **WHEN** a confidential client omits its required client authentication or requests public-client treatment
- **THEN** the server SHALL deny the exchange without changing that client's registration or otherwise relaxing confidential authentication
