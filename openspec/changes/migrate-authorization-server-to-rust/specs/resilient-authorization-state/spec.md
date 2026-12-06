# Spec Delta

## MODIFIED Requirements

### Requirement: Redis is authoritative for connected authorization state
While the system is connected, Cloud and Home SHALL store OAuth authorizations, authorization codes, consents, and browser sessions in a dedicated persistent Redis instance in Cloud under the active generation. Both instances SHALL share that state in steady state. During the bounded Java-to-Rust cutover or its rollback, each implementation SHALL use only its own state namespace and SHALL NOT try to interpret or migrate the other implementation's stored state. Registered clients, users, policy, and signing keys MUST remain outside Redis and reconstructible from GitOps and SOPS inputs.

#### Scenario: Connected flow survives an authorization-server restart
- **WHEN** an authorization-server pod restarts without changing the active generation or implementation
- **THEN** an unexpired browser session or OAuth flow stored in Redis SHALL remain available through the same stateful endpoint profile

#### Scenario: Redis reaches its memory limit
- **WHEN** Redis cannot accept additional authorization state within its configured memory bound
- **THEN** it SHALL reject the write rather than evicting existing authorization or session keys silently

#### Scenario: Stateful request crosses the Java-to-Rust boundary
- **WHEN** an existing central SSO session or in-flight OAuth flow from one implementation reaches the other during cutover or rollback
- **THEN** the receiving implementation SHALL reject or treat the foreign state as absent, require new authentication or a restarted flow as appropriate, and SHALL NOT read, mutate, or clean up the other implementation's state

#### Scenario: Transition converges on one implementation
- **WHEN** Cloud and Home have reconciled the same implementation and Redis is reachable
- **THEN** both instances SHALL share the active generation again without importing state from the other implementation

### Requirement: Recovery does not claim JWT revocation
Generation changes SHALL invalidate stored grants and sessions but SHALL NOT be treated as revocation of already issued self-contained JWTs. The Java-to-Rust cutover and rollback SHALL preserve the canonical issuer and signing material, including the public key identifier. Access tokens SHALL use a short configured lifetime, refresh-token grant issuance SHALL remain disabled, and recovery SHALL NOT rotate signing keys.

#### Scenario: JWT was issued before recovery
- **WHEN** a resource server receives an otherwise valid unexpired JWT issued before the generation changed
- **THEN** it SHALL continue normal issuer, signature, audience, scope, role, and expiry validation until that JWT expires

#### Scenario: Self-contained JWT was issued before cutover or rollback
- **WHEN** a resource server receives an otherwise valid unexpired JWT issued by the prior implementation
- **THEN** it SHALL be able to validate the same issuer, key and claims without using the prior implementation's stored OAuth or session data
