# Spec Delta

## ADDED Requirements

### Requirement: Explicit public native authorization-code clients

The Rust Authorization Server SHALL support declarative native client registration with token endpoint authentication method `none`. A public client SHALL have a client ID, one or more explicit redirect URIs, no client secret, and only the authorization-code grant. The issuer SHALL advertise the supported `none` authentication method in discovery, require PKCE with `S256` for each public-client authorization, and bind each code to the registered client, exact redirect URI, and PKCE challenge. Redemption SHALL enforce those bindings and consume the code at most once. Public clients SHALL be subject to the same configured interactive identity policy as confidential clients. Existing confidential and machine clients SHALL retain their configured authentication and grant requirements.

#### Scenario: Registered native client exchanges a code without a secret
- **WHEN** a registered public native client completes browser authorization at an exact registered redirect URI with `S256` PKCE and sends the matching client ID, redirect URI, and verifier to the token endpoint without a client secret
- **THEN** the server SHALL issue only the tokens and scopes authorized for that client and user

#### Scenario: Public-client authorization or redemption is invalid
- **WHEN** a public-client flow omits `S256` PKCE, fails the client, redirect, or verifier binding, attempts to reuse a redeemed code, or requests the client-credentials grant
- **THEN** the server SHALL reject the request without issuing tokens

#### Scenario: Public client configuration violates native-client constraints
- **WHEN** a public native client definition supplies a secret, omits an explicit redirect URI, disables required PKCE, or enables a grant other than authorization code
- **THEN** startup validation SHALL fail

#### Scenario: Confidential client cannot fall back to public authentication
- **WHEN** a confidential client omits its required client authentication or requests public-client treatment
- **THEN** the server SHALL deny the exchange without changing that client's registration or otherwise relaxing confidential authentication
