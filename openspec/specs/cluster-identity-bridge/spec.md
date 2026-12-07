# Cluster identity bridge

## Purpose

Define the shared OIDC issuer, identity mapping, authentication methods,
claims, secrets, and OAuth state behavior for Cloud and Home.

## Requirements

### Requirement: Cloud and Home expose one logical OIDC issuer
The authorization-server instances in `calcifer-cloud` and `calcifer-home` SHALL
publish the same explicit issuer, `https://auth.calcifer.tech`, and equivalent
issuer, JWKS, claim, and client contracts. Neither application authorization
logic nor token validation SHALL require a cluster-specific issuer. Stateful
endpoint selection is deployment transport configuration and is not inferred
from the issuer.

#### Scenario: Application discovers identity metadata from Cloud
- **WHEN** an application requests discovery through the public Cloud path
- **THEN** the response SHALL identify `https://auth.calcifer.tech` as issuer

#### Scenario: Application discovers identity metadata from Home LAN
- **WHEN** an application requests discovery through the Home LAN path
- **THEN** the response SHALL identify the same `https://auth.calcifer.tech`
  issuer

### Requirement: Canonical subjects are independent of provider and cluster
The server SHALL map every accepted authentication method to a stable
canonical subject. Google provider subjects, cluster names, and deployment
locations SHALL not be used as the application identity. Cloud and Home SHALL
emit equivalent subject and role claims for the same user.

#### Scenario: Google and password identify the same administrator
- **WHEN** the configured administrator authenticates once through Google and
  once through the local password method
- **THEN** both successful authorizations SHALL contain the same canonical
  subject and `admin` role

#### Scenario: Application validates a token from either cluster
- **WHEN** an application receives an unexpired token issued through either
  edge
- **THEN** it SHALL validate issuer, signature, audience, expiry, and roles
  without knowing which cluster issued it

### Requirement: Google authentication is optional to local availability
Both instances SHALL accept only explicitly configured, verified Google
identities when Google authentication is used, mapping each identity to its
configured canonical subject and group membership. Both instances SHALL support
independently configured local passwords, including the existing administrator
fallback, backed by a distinct per-user Argon2id or bcrypt hash supplied through
SOPS-managed Secrets so a Google outage does not prevent authentication where
password login is enabled. Local password authentication SHALL be accepted only
for users whose configured authentication methods explicitly include `password`
and whose own credential verifies. A Google-only user SHALL NOT be authenticated
by password, even when local password login is enabled for another user. Cloud
and Home SHALL apply equivalent user and authentication-method configuration. A
local login SHALL retain the normal browser OAuth/OIDC flow and client
authorization policy, including a client's required authentication method.
Missing, unsupported, or conflicting configured password bindings SHALL fail
configuration validation. Invalid local credentials SHALL fail without disclosing
whether the username is configured or eligible for password login.

#### Scenario: Home authenticates over LAN without Internet
- **WHEN** Home cannot reach Google and the configured administrator, whose
  authentication methods include `password`, submits the correct local
  password over the LAN path
- **THEN** the server SHALL complete the requested OAuth/OIDC authorization
  with the administrator's canonical subject and existing `admin` role

#### Scenario: Cloud authenticates while Home is unavailable
- **WHEN** the Home cluster or Home Internet path is unavailable and the
  administrator reaches a Cloud application
- **THEN** the Cloud instance SHALL independently complete an allowed Google or
  password authentication and issue a valid token with the same canonical
  identity and groups as Home

#### Scenario: Unconfigured Google identity attempts login
- **WHEN** Google returns a verified identity absent from the configured user
  catalog
- **THEN** authorization SHALL be denied without issuing a code or token

#### Scenario: Google returns an unverified email
- **WHEN** Google returns an allowed email without affirmative verified-email
  evidence
- **THEN** authorization SHALL be denied without issuing a code or token

#### Scenario: Google-only user attempts password login
- **WHEN** a user's configured methods include `google` but not `password`, and
  local password login is enabled for another user
- **THEN** the server SHALL reject that user's password authentication and
  SHALL NOT treat password login as a fallback for the Google-only account

#### Scenario: Google-only user signs in through Google
- **WHEN** a configured Google-only user authenticates with a verified Google
  identity
- **THEN** the server SHALL authorize the user with the configured canonical
  subject and groups without requiring or creating a local password

#### Scenario: Multiple password-only users sign in without Google
- **WHEN** two local-only users with different groups use their respective correct
  credentials with Google unreachable and the selected client permits their
  groups and authentication method
- **THEN** each SHALL be able to complete authorization and receive only their
  own canonical subject and configured group claims

#### Scenario: An invalid password attempt does not reveal account status
- **WHEN** a user attempts local login with an unknown username, a username not
  eligible for local login, or a password that does not match the named user,
  including another user's correct password
- **THEN** authorization SHALL fail without issuing a code or token or disclosing
  whether a local credential exists for that username

#### Scenario: Dual-method user signs in through either method
- **WHEN** a configured user successfully authenticates through Google and then
  through their own local password for a client that accepts both methods
- **THEN** both authorizations SHALL have the same canonical subject and groups

#### Scenario: Client requires Google authentication
- **WHEN** a user completes local password authentication but requests
  authorization for a client that requires Google authentication
- **THEN** the password session SHALL NOT satisfy that client's requirement or
  produce its authorization code

#### Scenario: Configured local password binding is invalid
- **WHEN** configuration references a missing or unsupported hash, or enables
  conflicting legacy and per-user password configuration
- **THEN** configuration validation SHALL reject the instance rather than silently
  enable a partial set of credentials

#### Scenario: Legacy administrator configuration continues to work
- **WHEN** an instance is upgraded with the existing valid single-account password
  configuration and no per-user password configuration
- **THEN** the same administrator credentials SHALL continue to work without
  changing the username, canonical subject, or groups

### Requirement: The login presentation is static and configuration-aware
The `/login` endpoint SHALL serve a versioned static HTML page with separate
CSS, JavaScript, and local Google icon assets. The page SHALL keep the Google
action available and SHALL display the password form only when local password
login is enabled. The password form SHALL retain CSRF protection.

#### Scenario: Password fallback is disabled
- **WHEN** a user opens the login page on an instance with local login disabled
- **THEN** the page SHALL show the Google action without a usable password form

#### Scenario: Password fallback is enabled
- **WHEN** a user opens the login page on an instance with local login enabled
- **THEN** the page SHALL load the protected password form and allow a valid
  password login without embedding the CSRF token in the static HTML

### Requirement: Tokens are interoperable and scoped
Cloud and Home SHALL use equivalent registered clients, audiences, scopes,
roles, short access-token lifetimes, and signing material required for
interoperability. Issued JWTs SHALL contain issuer, subject, expiry, audience,
scopes, and only the configured authorization claims. They SHALL not contain
cluster identity. The authorization server SHALL expose authorization-code
and client-credentials grants. It SHALL support `refresh_token` only for
explicitly opted-in public native clients with approved offline access, as
defined in `declarative-oidc-clients`.

#### Scenario: Client credentials work against either edge
- **WHEN** a configured private client requests an allowed scope through
  either Cloud or Home
- **THEN** it SHALL receive a short-lived JWT accepted by the configured
  resource servers

#### Scenario: Unauthorized scope is requested
- **WHEN** a client requests a scope not registered for it
- **THEN** both instances SHALL deny the request without issuing a JWT

#### Scenario: Client without refresh opt-in requests offline access or renewal
- **WHEN** a client without refresh opt-in requests the `refresh_token` grant or the `offline_access` scope
- **THEN** the authorization server SHALL deny the request without issuing a refresh token

### Requirement: Identity secrets remain encrypted and equivalent
Signing keys, Google secrets, client secrets, and password hashes SHALL be
provided through SOPS-encrypted Secrets in both overlays. The stable signing
material SHALL remain available across restarts and SHALL never be logged or
emitted by diagnostics.

#### Scenario: One instance restarts
- **WHEN** either authorization-server instance restarts while a JWT is still
  valid
- **THEN** both issuer paths SHALL continue to expose JWKS data that validates
  that JWT

#### Scenario: Authentication activity is logged
- **WHEN** either instance logs authentication or token activity
- **THEN** it SHALL omit passwords, hashes, email labels, client secrets,
  authorization codes, access tokens, and signing-key contents

### Requirement: OAuth state locality is explicit
The system SHALL use shared generation-scoped Redis authorization and
browser-session state while Cloud and Home are connected. During Home
isolation, new Home flows SHALL remain local to the active isolation epoch. No
flow SHALL be promised seamless continuation across an endpoint hostname,
store owner, isolation epoch, or Redis generation change.

#### Scenario: Normal Home application login while connected
- **WHEN** a user starts and completes a Home application's OAuth flow through the Home endpoint profile while Redis is available
- **THEN** Home SHALL handle the flow using the active shared Redis generation

#### Scenario: Home application login while isolated
- **WHEN** a user starts a Home application's OAuth flow after Home has entered isolation
- **THEN** Home SHALL handle the complete flow only through the active local isolation epoch

#### Scenario: Path or state generation changes during an active flow
- **WHEN** an active OAuth flow changes endpoint profile, store owner, isolation epoch, or Redis generation
- **THEN** the flow SHALL require restarting authentication rather than searching unsynchronized or obsolete state
