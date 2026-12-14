# Spec Delta

## ADDED Requirements

### Requirement: Approved Google identities receive stable Hibi accounts

Hibi SHALL resolve resource requests only from a valid Hibi session bound to a durable Hibi account. Google sign-in SHALL bind the canonical verified Google issuer and subject to that account; the first verified and explicitly admitted sign-in SHALL atomically create the account and binding only when no binding exists. The pair SHALL identify at most one account. Internal account IDs SHALL remain independent of token, issuer subject, sign-in method and email. Hibi SHALL NOT infer or reconcile identity from email or other profile claims. After cutover there SHALL be no automatic public admission, Calcifer group based admission, or implicit administrator access.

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

### Requirement: Existing Hibi accounts survive a verified provider migration

An explicitly authorized migration SHALL require fresh independent proof of the existing Hibi account and the Google identity before attaching the verified Google subject to the same account. The link SHALL be atomic, unique and safely repeatable for the same pair; an identity already linked elsewhere SHALL NOT be reassigned. Existing memberships, invitations, Shopping carts, archive data and personal cart order SHALL remain attached to their original durable account IDs. Retirement of the legacy issuer SHALL wait until the explicitly in-scope accounts have verified continuity; a failed or unresolved link SHALL NOT trigger account reset, silent merge or deletion.

#### Scenario: A linked participant signs in directly with Google after cutover
- **WHEN** a migrated user signs in without using Calcifer Authorization Server
- **THEN** Hibi opens the same account with the same spaces, Shopping data and personal order

#### Scenario: An unproven or conflicting identity is presented
- **WHEN** only an email matches, legacy ownership cannot be verified, or the Google subject belongs to another account
- **THEN** Hibi refuses the linkage without changing either account or its data

## REMOVED Requirements

### Requirement: Eligible Calcifer users receive a stable Hibi account just in time

**Reason**: Hibi no longer provisions accounts from Calcifer tokens or group membership.
**Migration**: Verify the new Google binding for each approved existing account without changing its internal ID; use Hibi-controlled admission for subsequent sign-ins.
