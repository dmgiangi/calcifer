# Spec Delta

## ADDED Requirements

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

## REMOVED Requirements

### Requirement: Eligible Calcifer users receive a stable Hibi account just in time

**Reason**: Hibi no longer provisions accounts from Calcifer tokens or group membership.
**Migration**: Register a fresh account with a verified Google proof when signup is enabled; do not transfer legacy account data.
