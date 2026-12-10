# Release the Hibi shopping catalog backend

## Why

Hibi should be able to add products and update their translations, icons, and quantity presets without requiring a new Android release. Shared shopping should also retain who added and removed an item and which catalog options were available when it was saved.

## What Changes

- Keep the small catalog and its retained history in Git. Package immutable manifests and shared content-addressed assets into each backend image. A catalog update requires a backend rebuild and deploy, not a new APK; clients can still download just the changed files.
- Keep existing shopping requests compatible while allowing clients to report the catalog revision and how the product and quantity were entered. Record that revision, the newest compatible revision on the backend at save time, and the verified catalog availability on both sides.
- Audit item creation using a server timestamp and authenticated account ID. Archive the complete item and catalog context on removal, adding the removal actor, timestamp, and cause, including when the parent cart is deleted.
- **Plan the production release on `calcifer-cloud`:** additive database migration, catalog reconciliation before serving HTTP, a verified and digest-pinned backend image, smoke checks, and rehearsed rollback. Approval of Git and image bundling does not authorize a Cloud rollout; activation still requires explicit operator approval and an approved archive access and retention policy.

## Capabilities

### New Capabilities

- `hibi-shopping-catalog-delivery`: Versioned public catalog distribution through immutable backend images and verified Cloud activation.

### Modified Capabilities

- `hibi-shared-shopping`: Add catalog provenance, actor audit, and transactional archival to shared shopping mutations without changing their existing access rules.

## Impact

Starts after approval of `agree-hibi-shopping-catalog-contracts`, in parallel with `define-hibi-shopping-catalog`. Backend development can use contract fixtures; the real module validator and reference bundle are required for the combined pre-production check in `align-hibi-shopping-catalog-integration`, not for starting backend work. Affects `app/hibi/shopping-catalog/`, `app/hibi/backend/`, the Hibi PostgreSQL schema, the existing backend image publication workflow, and the future Cloud rollout. No catalog Azure storage, PVC, new dependency, or production publisher CLI. The HTTP contract and PostgreSQL shopping audit are retained. No APK release, updater, archive browsing or restore API, free-text analytics, catalog generator, issuer changes, or `calcifer-home` changes are in scope.
