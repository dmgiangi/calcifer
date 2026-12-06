# Proposal

## Why

Recent authorization-server release workflows took 7m46s–8m45s; in the latest run the combined GraalVM build and native/JVM test step alone took 7m42s. Replace the Java native-image pipeline with a Rust service and lighter tests while preserving the identity and availability guarantees that both clusters rely on.

## What Changes

- Replace the Java/Spring service in `authorization-server/` with a Rust implementation. Preserve the canonical issuer, discovery and JWKS, login and logout, configured client policies, token claims, Traefik ForwardAuth, and the Google and local password login paths.
- Retain shared Redis state on Cloud in normal operation, Home-only local state during an outage, and automatic generation-based recovery. Keep existing resource bounds, probes, and observability contracts.
- **BREAKING (one-time cutover)**: Central SSO sessions and in-flight, stateful OAuth flows from Java are not migrated. Affected users authenticate again on Rust. Self-contained JWTs remain verifiable under their existing validity and policy checks; no signing key rotation or client re-registration is required.
- Replace the GraalVM-specific test suite with fast Rust tests, HTTP contract and Redis integration tests, and a smoke test of the release image. Keep test and build durations visible in the normal CI runs without requiring a separate benchmark campaign.
- Continue publishing one immutable `linux/amd64` image to GHCR and promoting its digest through Flux to both clusters. Plan and rehearse cutover and rollback; a single Git commit does not make both reconciliations simultaneous.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `authorization-server-release-delivery`: Build and test the Rust service, verify the actual release image, expose timings in normal CI runs, and preserve symmetric immutable promotion and rollback.
- `resilient-authorization-state`: Explicitly allow the one-time state boundary between Java and Rust during cutover and rollback, without relaxing shared state or isolation guarantees in steady state.

## Impact

- `authorization-server/`: service, bundled login assets, build and test tooling, runtime image, and operational documentation.
- `.github/workflows/`: PR checks and GitHub Actions release, publication, and digest promotion.
- `calcifer-cloud` and `calcifer-home`: authorization-server overlays and Cloud Redis namespace access; canonical DNS, TLS, ingress and client configuration remain in place.
- Grafana browser and machine access, Home Assistant, Homepage, and other configured clients retain their existing endpoint and identity contracts. The operational exception is limited to central SSO and outstanding flows at the implementation boundary.
