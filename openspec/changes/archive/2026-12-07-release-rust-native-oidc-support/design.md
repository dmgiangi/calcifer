# Design

## Context

Both edges already run Rust. The working diff adds generic public-client behavior in `authorization-server/src/{config,interactive,issuer,keys}.rs` and mixes generic assertions with a Hibi-specific fixture in `authorization-server/src/test_support/browser_contract.rs`. The multi-user source at `b9bef15` is already archived and is part of the next image, not a live identity migration.

## Goals / Non-Goals

**Goals:** Make the issuer source and its verification independent of Hibi, and prove that the candidate works with current production inputs and can be reverted without changing them.

**Non-Goals:** Change release workflows, move to a per-user catalog, change configured login methods or signing material, or add a Hibi deployment, registration, or account binding.

## Decisions

### Keep the capability opt-in and verify the issuer on its own

Use only explicit `none` registrations for public clients; absence of a secret never makes a confidential client public. Keep the generic `at+jwt` access-token type and signed client binding for public clients only. Extract or generalize the standalone issuer assertions using synthetic registration, callbacks, resource audience, scopes and disposable identities. Leave the concrete Hibi client/group/audience/scope and API contract to Hibi's fixture and real end-to-end tests. Prior mixed-tree tests are context, not evidence for a separately reviewed source revision or release image.

### Promote one tested artifact and change only the image field

Use [Rust release candidates](../../../../docs/authorization-integration.md#rust-release-candidates-no-deployment): select a reviewed source commit and unused SemVer, run the manual candidate workflow, then separately approve publication of that run's exact tested `linux/amd64` artifact without rebuilding. Verify the registry manifest digest and platform using the publication evidence; a Docker image ID or config digest is not the deployable digest. Publication alone authorizes no cluster changes.

Record the exact previous Rust registry digest currently pinned for both overlays, verify it is available and compatible with their unchanged inputs, and retain it as the rollback target. Stop if the pair is not on the expected common Rust baseline. Use [runbook §1](../../../../docs/authorization-server-rust-cutover.md#1-offline-render-rehearsal-for-rust-releases) with the verified candidate digest. Render Cloud and Home offline in scratch with synthetic Secret stubs; check that only the image changes and that restoring the prior pins exactly reproduces both baseline renders. Validate candidate and prior Rust config/startup compatibility separately with representative current inputs and synthetic credentials; no real Secrets or state are needed for the rehearsal. A render neither checks the image/platform nor proves Flux or Redis behavior.

After explicit operator approval, change only the image digest in `clusters/apps/authorization-server/overlays/cloud/image-patch.yaml` and `clusters/apps/authorization-server/overlays/home/image-patch.yaml` in one reversible commit, separate from source and image publication. Keep catalog, registrations, users, scopes, login methods, DNS/TLS, Secrets and signing keys/JWKS, Redis configuration and data unchanged.

## Risks / Trade-offs

- Flux reconciles Cloud and Home independently → verify each revision, actual running digest, readiness, discovery/JWKS, and existing client behavior before acceptance; verify at the respective edges using normal DNS/TLS.
- Startup and rendering can pass while a real OAuth flow regresses → compare existing confidential browser and machine clients with their baseline, including token/scopes behavior and an operator-run interactive check for configured login methods where relevant. Observe errors and Redis-backed behavior without recording sensitive values or changing Redis. Leave acceptance open if required evidence is missing.
- A partial rollout or service regression is not acceptable → stop promotion/acceptance, revert the image-only commit to the exact captured prior Rust digest for both clusters, then verify Flux, workload health, and affected clients on both. Do not rebuild, change inputs, or try a Java fallback.

## Migration Plan

1. Review and commit the isolated issuer source and standalone tests; do not include Hibi app, backend, fixture registration, or runtime manifests.
2. Stage the candidate and review its evidence. Separately approve publication, verify registry identity/platform, then complete offline compatibility and paired render/rollback rehearsal.
3. With explicit approval, submit the separate image-only GitOps commit, verify both clusters and existing clients, and either accept or revert it. Record only non-sensitive evidence.
4. Only after release acceptance, sync the delta to the main spec and archive this change. Leave Hibi activation deferred until this change is closed and its separate approvals are given.
