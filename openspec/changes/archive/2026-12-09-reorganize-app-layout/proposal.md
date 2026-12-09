# Proposal

## Why

Application sources are split between the repository root and `app/`, and Hibi's Android and backend projects are not grouped as one product. A consistent layout makes it easier to find application code and distinguish it from the Kubernetes configuration under `clusters/`.

## What Changes

- Move `authorization-server/`, `update/`, and `therment/` to `app/authorization-server/`, `app/update/`, and `app/therment/`.
- Group `app/hibi-android/` and `app/hibi-backend/` under `app/hibi/` as `android/` and `backend/`.
- Update checkout-relative paths used by CI, builds, local verification, tooling, ignore rules, and current contributor and operator instructions.
- **BREAKING (checkout paths only):** Local scripts, IDE projects, and tooling outside this repository that refer to the old source paths must be updated. No compatibility directories or symlinks are planned.
- Preserve application behavior, build and publication contracts, deployment configuration, and identifiers. This change does not publish, deploy, flash, or update any live system.

## Capabilities

### New Capabilities

None. This is a source-tree refactor.

### Modified Capabilities

None. Existing product, release, verification, and operations requirements remain in effect; only their source locations change.

## Impact

The change touches five source trees, GitHub Actions paths, Hibi's Gradle integration with the two Rust services, repo-root lookup in local scripts and tests, and current developer and operator documentation. The Cloud and Home GitOps trees, published image names, runtime endpoints, Android application IDs, and signing identity remain unchanged.
