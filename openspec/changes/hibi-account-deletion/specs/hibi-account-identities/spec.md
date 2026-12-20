# Spec Delta

## MODIFIED Requirements

### Requirement: Approved Google identities receive stable Hibi accounts

Hibi SHALL resolve resource requests only from a valid Hibi session bound to a durable Hibi account. Google sign-in SHALL bind the canonical verified Google issuer and subject to that account; the first verified and explicitly admitted sign-in SHALL atomically create the account and binding only when no binding exists. The pair SHALL identify at most one active account. Deletion SHALL permanently retire the Hibi account and remove its binding. A later registration with the same verified Google identity SHALL require normal signup or admission under the active policy and SHALL create a different account without inherited memberships, access rights or settings. Internal account IDs SHALL remain independent of token, issuer subject, sign-in method and email. Hibi SHALL NOT infer or reconcile identity from email or other profile claims. Explicitly enabled Google registration MAY admit a previously unbound verified Google subject. Calcifer group based admission and implicit administrator access SHALL NOT be allowed.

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

#### Scenario: A deleted user later registers again
- **WHEN** an identity whose previous account was deleted completes normal sign-in while eligible for fresh registration
- **THEN** the new account SHALL receive a different internal ID and SHALL NOT resolve the retired account or inherit its memberships, carts, permissions or personal state
- **AND** when registration is closed and no fresh admission exists, sign-in SHALL NOT recreate or recover the retired account
