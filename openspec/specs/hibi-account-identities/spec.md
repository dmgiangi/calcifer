# Hibi account identities

## Purpose

Give each Hibi user a durable application identity and preserve it independently of credentials, sessions, and contact addresses.

## Requirements

### Requirement: Eligible Calcifer users receive a stable Hibi account just in time

Hibi SHALL resolve an account only from a validated Hibi access token issued by the configured Calcifer issuer for the Hibi API and client. Eligibility to sign in SHALL remain governed by the issuer's existing `hibi-users` policy. The first authenticated request that requires a Hibi account SHALL atomically create an internal account and bind it to the verified issuer and subject when no binding exists. That pair SHALL identify at most one Hibi account. The account ID SHALL be independent of the token, issuer subject, authentication method, and email. The application SHALL NOT infer or reconcile identity from email or other profile claims. Unauthenticated requests and tokens failing the access-token contract SHALL NOT create accounts or bindings.

#### Scenario: Concurrent first requests resolve to one account
- **WHEN** the same eligible Calcifer subject makes overlapping first account requests
- **THEN** all successful requests SHALL resolve to the same internal account and one identity binding, with no orphan account

#### Scenario: Returning user renews their session
- **WHEN** a user presents a different valid access token for their already bound issuer and subject
- **THEN** Hibi SHALL resolve the existing account and preserve its memberships

#### Scenario: Different subjects are not linked from profile information
- **WHEN** valid requests from two different eligible Calcifer subjects include the same email or profile claim
- **THEN** Hibi SHALL keep their accounts separate

#### Scenario: Unsupported or invalid credentials cannot provision an account
- **WHEN** an account request uses a missing, invalid, or expired token, an ID token, or an access token for another issuer, audience, or client
- **THEN** Hibi SHALL deny the request without creating an account or identity binding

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
