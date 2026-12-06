# Design

## Context

See [proposal.md](proposal.md) for motivation. The current service is simultaneously an OIDC issuer, a relying party for Google, a password-login and SSO endpoint, and Grafana's Traefik ForwardAuth service. Public and LAN traffic use the same `auth.calcifer.tech` hostname and stable signing material. Cloud Redis is authoritative when connected; Home alone can fall back to an isolated in-memory epoch. Java stores Spring objects in Redis and its current Redis principal is restricted to `auth:*`. The release pushes one digest into both overlays, but each Flux controller reconciles independently.

## Goals / Non-Goals

**Goals:** Preserve the externally visible identity, availability, and operational contracts; remove the GraalVM and duplicate native-test pipeline without losing behavioral coverage; make the first promotion and its rollback reversible without modifying legacy data.

**Non-Goals:** No Java state conversion, signing key or client credential rotation, new grant types, changes to claim policy, DNS/TLS redesign, or requirement for a seamless handoff of an in-flight browser login. The SSO interruption is limited to crossing the implementation boundary; sessions must still survive ordinary same-version restarts while connected.

## Decisions

### Keep the identity surface, not the Spring internals

Use one Rust HTTP service with separately testable OAuth/OIDC, login and policy, and state components. Use maintained libraries for protocol primitives, signing and verification, password hashing, Redis, and HTTP rather than writing cryptography or treating an OAuth client SDK as an issuer. Check candidate issuer components against the required endpoints, grants, PKCE, claims, errors, and extensibility; cover the resulting issuer surface with conformance and client contract tests. Evaluate dependency maturity and build cost before selecting the crates. Reusing Spring on the JVM would remove native-image build overhead with less migration risk, but would not meet the chosen Rust direction. An off-the-shelf identity service would need to reproduce the Home-only isolation and generation recovery contract before it could replace this service.

Proposed dependency sequence (no versions selected yet): start with `axum` and `tokio` for HTTP and async execution, `serde` and `serde_json` for typed config and HTTP JSON, and `yaml_serde` for the existing mounted catalog. For later slices, evaluate `jsonwebtoken` with the AWS-LC backend for RSA signing and public JWKS, `openidconnect` as the Google relying party, `bcrypt` and `argon2` for existing hash formats, and `redis` for async access and atomic scripts. `openidconnect` is not a complete issuer; `oxide-auth` supplies OAuth flows but its documented PKCE extension targets public clients and does not cover the existing confidential-PKCE/OIDC surface as a drop-in. Keep any missing issuer-specific behavior inside the contract-tested service and do not replace maintained crypto primitives with local implementations. Approve and lock dependencies as each slice needs them.

Keep the current versioned static login/session assets when practical and preserve the canonical Google callback, endpoint discovery, externally consumed paths, CSRF protection, and browser session behavior. Existing client catalog and environment inputs stay stable except for explicit Redis cutover wiring. Load the existing RSA PEM and expose the existing `kid`; retain public-only JWKS and maintain token claims, audiences, scopes, and expiration. Revalidate client policy against the current user catalog when authorizing or exchanging codes, including when the browser session was restored. Keep Google allowlisting and verified email checks, and accept existing SOPS-supplied bcrypt and Argon2id password hash formats where enabled. Preserve the ingress trust boundary around Grafana ForwardAuth rather than treating its trusted headers as client input.

### Separate state formats and keep the Cloud/Home state machine

Use explicitly versioned Rust state records and a distinct Redis namespace (for example `auth-rust`), with narrow ACLs and credentials managed through SOPS. Keep the Java `auth` namespace and ACL intact. Give Rust's data, generation markers, recovery leases and gates, and cleanup operations the Rust namespace; use an explicit separation for browser session identifiers or cookies so that the two implementations do not mistake each other's state for their own. This avoids a Java serialization compatibility layer, dual writes, and inconsistent partial state migration. Keep credential and catalog configuration outside Redis.

The currently registered clients skip end-user consent in Java, so the Rust issuer preserves that behavior and does not fabricate consent records. Rust stores only the state produced by the current flows: browser sessions, authorization codes, and records used by UserInfo.

Obsolete Redis generations become unreadable when the generation advances. All data records already have bounded Redis TTLs, so physical cleanup relies on those expirations rather than granting the Rust identity database-wide `SCAN` access. Control, lease, and gate keys are separate from the expiring data records.

Keep one state route for a request, with generation and owner checks on state operations and no local retry after ambiguous Redis results. Preserve one-time code consumption, known TTLs, Home hysteresis and fresh isolated state, Cloud fail-closed behavior, and fenced recovery. Exercise draining, lease expiry, and lost recovery responses; a recovery whose result is unknown must not advance the generation twice. Within one Rust generation, connected Cloud and Home must be able to continue the same session or authorization flow. Keep state-backed operations distinct from stateless verification of already issued JWTs.

### Test the image that will be published

Run fast policy, configuration, and state-machine tests with controllable time and fault injection. Use HTTP contract tests with synthetic identities and an upstream fixture, and a bounded real Redis integration suite with both runtime roles. Cover discovery/JWKS, authorization-code and PKCE, redirect validation, single-use codes including concurrent redemption, token and UserInfo claims, client credentials and ForwardAuth, SSO/logout, cross-cluster and restart continuity, and Home isolation/recovery. Retire GraalVM-specific tests rather than porting Netty buffer or AOT reflection assertions. Test the packaged image once before publication under the non-root and read-only settings used by Kubernetes; promote that image rather than rebuilding after smoke checks.

Keep the Cargo crate at `authorization-server/` and its HTTP and operational contracts in Rust alongside the source. Normal `cargo test` runs unit and local HTTP tests; checks that need Docker or `kubectl kustomize` are explicit opt-ins and use only disposable fixtures. Pin the toolchain, lock dependencies, and cache build outputs where useful without relying on caches for correctness. Split testing and the production image build into identifiable steps in the normal GitHub Actions workflows so their durations are visible. The historic Java run is context, not a per-test baseline; no repeated benchmark, publication exercise, or percentage threshold is required to promote Rust.

## Risks / Trade-offs

- **OAuth/OIDC behavior drifts** → Capture Java's externally visible behavior first and check Rust against it, including denied flows, client-specific claims, UserInfo, forwarded headers, and smoke tests with Grafana, Home Assistant and Homepage.
- **Flux temporarily serves Java and Rust at different edges** → Announce the possible reauthentication, use a bounded maintenance window, track convergence on both clusters, and roll back both if one cannot reconcile. Do not introduce production issuer aliases or route normal traffic to an extended mixed-version canary.
- **The shared Redis instance has limited space or ACL changes interrupt service** → Stage narrow access before switch, verify both keyspaces and memory headroom without changing the eviction policy, and retain both namespaces for the rollback window. Stage any restart required for the ACL change separately from authorization cutover.
- **A Rust debug test suite and optimized image build duplicate work** → Keep both phases visible in CI and use lean dependencies and appropriate cache and profile choices rather than dropping checks.
- **Rollback image starts with Rust-only configuration** → Include the image and matching state/credential references in the reversible cutover commit; verify both Flux rollbacks in rehearsal and retain the old digest and credential wiring.

## Migration Plan

1. Capture the Java contract fixtures. Produce a Rust candidate and test it in an isolated environment with separate credentials and synthetic identity data; production routes and clients stay on Java. Rehearse outage, cutover, and rollback there.
2. Before any production switch, stage the Rust Redis access and confirm least-privilege separation and capacity. Retain the Java image digest, namespace, and credentials. Confirm the candidate fits current resource limits, passes functional and operational acceptance, and the operator has explicitly approved the production window.
3. Promote the verified Rust digest and matching state configuration for both overlays in one reversible GitOps commit. During the mixed-version window, expect affected browser flows to restart. Observe readiness, Redis mode, and health on both clusters; verify canonical login and JWT compatibility through their intended paths once both converge.
4. If either cluster fails to converge in the agreed window or behavior regresses, revert that commit and verify both clusters are back on the Java digest with Java state access. Affected workflows can require a fresh login in either direction; do not copy records between namespaces or rotate keys as part of rollback. Retain the old digest and Java state access through the agreed rollback window; retire obsolete runtime wiring separately once rollback is no longer required. The Java source and GraalVM build workflow can be removed before cutover because rollback uses only the published immutable image and the original runtime settings.
