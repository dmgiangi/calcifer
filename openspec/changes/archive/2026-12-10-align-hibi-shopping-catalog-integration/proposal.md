# Align the Hibi shopping catalog implementations

## Why

The catalog module and Hibi backend can be developed in parallel, but isolated tests cannot prove that the packer accepts the real module bundle or that startup reconciliation, HTTP delivery, and audit agree across revisions.

## What Changes

- Update the local integration check to use the real catalog, validator, packer, and multiple backend starts with different image-directory fixtures on disposable PostgreSQL.
- Record new evidence for shared assets, failed startup, higher-revision content rollback, and Shopping provenance and archival. Keep the older filesystem results as historical evidence only.

## Capabilities

### New Capabilities

None. This change verifies existing specification contracts and adds no product behavior.

### Modified Capabilities

None. Contract or application fixes go back to their owning changes.

## Impact

Can plan the integration harness from the agreed contract while `define-hibi-shopping-catalog` and `release-hibi-backend-shopping-catalog` develop independently. The final check requires both implementation handoffs, not production deployment or a new APK. Its evidence is a gate for the Cloud rollout, which the backend change still owns.
