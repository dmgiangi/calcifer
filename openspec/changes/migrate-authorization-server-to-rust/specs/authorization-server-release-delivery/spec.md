# Spec Delta

## MODIFIED Requirements

### Requirement: One immutable release is promoted to both clusters
The repository SHALL contain a `workflow_dispatch`-only release workflow that validates an explicit version, builds and tests the Rust authorization server, verifies the exact `linux/amd64` release image, and publishes an immutable GHCR reference. Successful promotion SHALL update both Cloud and Home overlays to the same image digest.

#### Scenario: Maintainer dispatches a valid release
- **WHEN** an authorized maintainer dispatches the workflow with a valid version and all verification passes
- **THEN** it SHALL publish one immutable artifact and promote that verified image's digest to both overlays

#### Scenario: Invalid version is provided
- **WHEN** the workflow receives invalid or unsafe version input
- **THEN** it SHALL fail before publishing or modifying either overlay

#### Scenario: Tests or image verification fail
- **WHEN** the release's behavioral checks or the runtime smoke test fails
- **THEN** neither Cloud nor Home SHALL be promoted to the candidate digest

### Requirement: Rollback is symmetric
The GitOps configuration SHALL allow a prior image digest and any implementation-specific runtime configuration needed by that digest to be restored for both clusters without rebuilding the image. Rollback from the initial Rust release SHALL not depend on reading, rewriting, or deleting the Rust authorization data.

#### Scenario: Maintainer rolls back a release
- **WHEN** the promotion commit is reverted
- **THEN** Flux SHALL reconcile the prior digest and compatible runtime configuration in both clusters

#### Scenario: Maintainer rolls back the Java-to-Rust transition
- **WHEN** either cluster has reconciled the Rust cutover and the cutover commit is reverted
- **THEN** both clusters SHALL return to the retained Java digest and matching state configuration without changing the issuer or client registrations

## ADDED Requirements

### Requirement: Rust CI runs focused behavioral checks
Pull requests that change the Rust service SHALL run focused behavior tests without a separate AOT or native-test compilation pipeline. Release checks SHALL exercise OAuth/OIDC contracts, Redis-backed state and Cloud/Home outage behavior, and SHALL verify the runtime image rather than substituting compiler-specific probes for behavior tests.

#### Scenario: Maintainer reviews a normal Rust release run
- **WHEN** a maintainer reviews GitHub Actions job timing
- **THEN** test and image build durations SHALL be visible in separate steps without a benchmark-only publication run

#### Scenario: Candidate image is smoke-tested before promotion
- **WHEN** CI verifies the candidate image
- **THEN** it SHALL verify startup under the Kubernetes runtime restrictions, health and readiness, issuer discovery, and the public JWKS using the same image that would be published
