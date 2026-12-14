# Hibi account identities

## Purpose

Give each Hibi user a durable application identity and preserve it independently of credentials, sessions, and contact addresses.

## Requirements

### Requirement: Approved Google identities receive stable Hibi accounts

Hibi SHALL resolve resource requests only from a valid Hibi session bound to a durable Hibi account. Google sign-in SHALL bind the canonical verified Google issuer and subject to that account; the first verified and explicitly admitted sign-in SHALL atomically create the account and binding only when no binding exists. The pair SHALL identify at most one account. Internal account IDs SHALL remain independent of token, issuer subject, sign-in method and email. Hibi SHALL NOT infer or reconcile identity from email or other profile claims. Explicitly enabled Google registration MAY admit a previously unbound verified Google subject. Calcifer group based admission and implicit administrator access SHALL NOT be allowed.

#### Scenario: Concurrent first requests resolve to one account
- **WHEN** the same explicitly admitted Google subject makes overlapping first sign-ins
- **THEN** all successful requests resolve to the same internal account and one identity binding without an orphan account

#### Scenario: Returning user renews their session
- **WHEN** a user presents a different valid Hibi session credential for their already bound identity
- **THEN** Hibi resolves the existing account and preserves its memberships

#### Scenario: Different subjects are not linked from profile information
- **WHEN** two verified Google subjects provide the same email or other profile claims
- **THEN** Hibi keeps the identities separate and never gives one the other's account or memberships

#### Scenario: Unsupported or unapproved credentials cannot provision an account
- **WHEN** a resource request carries a provider token rather than a Hibi access credential, or a sign-in fails verification or admission
- **THEN** Hibi denies the request without creating an account or identity binding

### Requirement: Hibi can enable registration for verified Google identities

When public signup is enabled, normal sign-in with a verified Google assertion and a valid one-time challenge SHALL admit a previously unbound subject and atomically create one fresh account, binding and Hibi session. No activation code SHALL be required in public mode. The account SHALL NOT inherit memberships, carts or `hibi.time.read` and SHALL NOT link to Calcifer data. A previously bound but no longer admitted Google subject SHALL NOT regain access through public signup. Turning signup off SHALL stop fresh registration without invalidating still-admitted users.

#### Scenario: New signup creates an isolated account
- **WHEN** a previously unbound subject signs in with a valid Google assertion while signup is open
- **THEN** the user receives one fresh account with no inherited legacy or shared Shopping access

#### Scenario: Signup fails closed
- **WHEN** an assertion or challenge is invalid, expired or reused, or the binding exists but its admission was removed
- **THEN** signup grants no admission or session and leaves existing accounts and data unchanged

### Requirement: Backend brings its durable schema up to date before serving

The Hibi backend SHALL use PostgreSQL for durable Hibi state. Against the provisioned database, the backend SHALL apply pending versioned schema migrations and validate previously applied migrations before accepting traffic. Concurrent backend starts SHALL NOT apply the same migration more than once. An unavailable database, failed migration, or incompatible schema SHALL prevent readiness rather than cause fallback to transient storage. A successful schema upgrade SHALL preserve existing Hibi accounts and space state.

#### Scenario: A new deployment starts against an empty database
- **WHEN** the backend starts with a reachable empty PostgreSQL database provisioned for Hibi
- **THEN** the backend SHALL initialize its schema without a separate manual schema setup step and become ready only after successful migration

#### Scenario: Backend restarts or upgrades with existing data
- **WHEN** the backend starts again against an already initialized database
- **THEN** previously applied migrations SHALL NOT be replayed, pending migrations SHALL be applied before serving, and existing accounts, spaces, and membership history SHALL be preserved

#### Scenario: The database or schema is not usable
- **WHEN** PostgreSQL is unreachable or a required schema migration cannot be applied or validated
- **THEN** the backend SHALL NOT become ready or serve requests against an uninitialized or alternative store
