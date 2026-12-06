# Authorization server release delivery

## Purpose

Define immutable authorization-server builds, symmetric promotion, and
rollback across the Cloud and Home clusters.

## Requirements

### Requirement: One immutable release is promoted to both clusters
The repository SHALL provide `workflow_dispatch`-only candidate and publication workflows that validate an explicit version, build and test the Rust authorization server, and publish the exact verified `linux/amd64` artifact as an immutable GHCR reference without rebuilding it. Publication SHALL NOT alter either cluster. An operator-approved GitOps promotion SHALL update both Cloud and Home overlays to the same verified image digest in one commit.

#### Scenario: Maintainer dispatches a valid release
- **WHEN** an authorized maintainer builds a candidate, publishes the verified artifact, and approves promotion
- **THEN** the two overlays SHALL pin the exact published image digest and neither SHALL use a mutable tag

#### Scenario: Invalid version is provided
- **WHEN** a release workflow receives invalid or unsafe version input
- **THEN** it SHALL fail before publishing or modifying either overlay

#### Scenario: Tests or image verification fail
- **WHEN** the release's behavioral checks or the runtime smoke test fails
- **THEN** neither Cloud nor Home SHALL be promoted to the candidate digest

### Requirement: Rollback is symmetric
The GitOps configuration SHALL allow a prior supported image digest and any runtime configuration needed by that digest to be restored for both clusters without rebuilding the image. During the operator-approved Java-to-Rust rollback window, rollback from the initial Rust release SHALL not depend on reading, rewriting, or deleting the Rust authorization data. An explicitly approved retirement of legacy Redis access closes that rollback path; it SHALL NOT remove the published Java image or depend on deleting legacy data.

#### Scenario: Maintainer rolls back a release
- **WHEN** the promotion commit is reverted
- **THEN** Flux SHALL reconcile the prior digest and compatible runtime configuration in both clusters

#### Scenario: Maintainer rolls back the Java-to-Rust transition
- **WHEN** either cluster has reconciled the Rust cutover and the cutover commit is reverted within the agreed Java rollback window
- **THEN** both clusters SHALL return to the retained Java digest and matching state configuration without changing the issuer or client registrations

### Requirement: Rust CI runs focused behavioral checks
Pull requests that change the Rust service SHALL run focused behavior tests without a separate AOT or native-test compilation pipeline. Release checks SHALL exercise OAuth/OIDC contracts, Redis-backed state and Cloud/Home outage behavior, and SHALL verify the runtime image rather than substituting compiler-specific probes for behavior tests.

#### Scenario: Maintainer reviews a normal Rust release run
- **WHEN** a maintainer reviews GitHub Actions job timing
- **THEN** test and image build durations SHALL be visible in separate steps without a benchmark-only publication run

#### Scenario: Candidate image is smoke-tested before promotion
- **WHEN** CI verifies the candidate image
- **THEN** it SHALL verify startup under the Kubernetes runtime restrictions, health and readiness, issuer discovery, and the public JWKS using the same image that would be published
