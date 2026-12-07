# Spec Delta

## ADDED Requirements

### Requirement: Connected refresh sessions obey authorization-store ownership and fencing

In production, Cloud and Home SHALL share active refresh-session state, including consumed-token verifiers and revocation state, in the connected Redis generation. Issuance, rotation and reuse revocation SHALL require the authoritative connected state; the issuer SHALL NOT mint or redeem a refresh token against a Home-local fallback. A refresh mutation with an unconfirmed outcome SHALL fail without returning success or attempting the mutation on another route. Refresh sessions and their associated consumed-token verifiers SHALL NOT cross a generation boundary. Existing code-only isolation behavior SHALL remain unchanged.

#### Scenario: Active refresh session survives issuer restart or another connected issuer handles it
- **WHEN** an issuer pod restarts in the same active generation or another connected issuer instance serves a valid refresh request
- **THEN** it SHALL honor the same current token, consumed-token history, and revocation state

#### Scenario: Authoritative refresh state is temporarily unavailable
- **WHEN** Cloud cannot reach Redis or Home is isolated, or the issuer cannot confirm a refresh mutation
- **THEN** the issuer SHALL return temporary failure for the offline-grant operation without issuing tokens on another route or redoing an ambiguous mutation

#### Scenario: Refresh state predates recovery
- **WHEN** Home reconnects and recovery advances the generation, and a client presents a refresh token from the previous generation
- **THEN** the issuer SHALL reject it without searching or importing old state

## MODIFIED Requirements

### Requirement: Recovery does not claim JWT revocation

Generation changes SHALL invalidate stored grants and sessions, including explicitly enabled refresh sessions, but SHALL NOT be treated as revocation of already issued self-contained JWTs. The Java-to-Rust cutover and rollback SHALL preserve the canonical issuer and signing material, including the public key identifier. Access tokens SHALL use a short configured lifetime, refresh-token grant issuance SHALL remain disabled for clients that have not explicitly opted in, and recovery SHALL NOT rotate signing keys.

#### Scenario: JWT was issued before recovery
- **WHEN** a resource server receives an otherwise valid unexpired JWT issued before the generation changed
- **THEN** it SHALL continue normal issuer, signature, audience, scope, role, and expiry validation until that JWT expires

#### Scenario: Self-contained JWT was issued before cutover or rollback
- **WHEN** a resource server receives an otherwise valid unexpired JWT issued by the prior implementation
- **THEN** it SHALL be able to validate the same issuer, key and claims without using the prior implementation's stored OAuth or session data
