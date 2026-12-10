# Design

## Context

`agree-hibi-shopping-catalog-contracts` owns the shared v1 interfaces. `define-hibi-shopping-catalog` produces the bundle and standalone validator. `release-hibi-backend-shopping-catalog` owns the import, delivery, shopping persistence, and Cloud release.

## Goals / Non-Goals

**Goals:** Run the actual data and backend implementations together and record a reproducible pass for the candidate that will be promoted.

**Non-Goals:** Changing catalog/API contracts, silently repairing either implementation inside the harness, running against live carts, or deploying anything.

## Decisions

- The integration handoff is the data implementation passing its local validation and the backend **implementation** passing its local checks. Backend production tasks may still be incomplete. The integration harness may be prepared earlier against the agreed interface.
- Update `tests/hibi_shopping_catalog_integration.py` to use disposable PostgreSQL and the real packer, validator, startup reconciliation, and HTTP router. Pack the checked-in bundle and temporary Banane, iconless, and higher-revision rollback variants into separate image-directory fixtures. Start the backend separately for each package against the same fixture database, stopping the prior process between revisions. Do not edit the canonical seed, run a production publisher, or publish fixture images.
- Verify deterministic manifests, exact asset bytes and a reused SVG hash, current and stale ETags, historical digests remaining available, and the iconless three-file manifest. Reject invalid inputs at packing and tampered packages at startup; a failed startup must not move the registered revision. The backend release change separately owns actual image packaging, predecessor checks, and the restore/monotonicity rehearsal.
- Exercise the protected create and delete flows with synthetic accounts and fixture carts. Verify revision provenance for `Banane`, a typed preset for Pane, a legacy request, partially malformed context, unknown draft revision, and archive retention with original actors/payload after direct and parent-cart deletion. Use the contracts change's audit decision table for expected comparisons. Use the audit store for assertions; do not add a public history endpoint.
- Record the exact source revision(s), bundle and manifest digests, and commands/results without fixture account IDs or private payloads. Attach evidence to the candidate accepted by the backend rollout. If a fix changes the packer, bundle, or backend behavior under test, rerun the check on the new combined candidate. Fixes belong to the owning development change; changes to the contract belong to the contracts change.

## Risks / Trade-offs

- **Waiting for the whole backend change would deadlock release** → Require only the implementation handoff for alignment. Alignment gates backend production approval and does not require production evidence itself.
- **An in-memory mock could hide a format disagreement** → Use the real validator, packer, startup code, database, and API. Isolate infrastructure, not the contracts under test.

## Migration Plan

None. All writes use disposable local fixtures. Cloud promotion and production rollback remain with the backend change.
