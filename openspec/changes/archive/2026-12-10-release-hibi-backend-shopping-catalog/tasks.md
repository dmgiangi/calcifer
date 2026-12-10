# Tasks

Start after approval of `agree-hibi-shopping-catalog-contracts`. Git and image bundling is approved for the small catalog; this is not Cloud approval. Completed audit tasks and filesystem results are historical. Passing disposable checks of the image-directory candidate are the handoff to alignment.

## 1. Package and activate compatible catalog revisions

- [x] 1.1 Track `revision.txt` and retained full bundles in `history/<revision>/`. Add the Python packer using the real validator; verify deterministic manifest bytes, shared hash objects across Banane revisions, and the iconless three-file manifest. Copy output into the read-only image without catalog Azure storage, PVC, new dependency, or production publisher CLI.
- [x] 1.2 Extend the immutable `0.1.0-android-localization.N` release workflow. Verify `.2` only bootstraps from the verified `.1` legacy image, and later tags compare exact historical manifest bytes from the digest-pinned predecessor and verify the candidate objects against their hashes. A backend-only candidate needs exact bytes at the same revision, changed content needs a higher revision, and an unavailable or invalid baseline stops release. Keep the localization baseline gate and smoke the exact candidate image before publication.
- [x] 1.3 Validate and reconcile the image package, registry, and audit lookup before serving HTTP, under a PostgreSQL advisory lock. Verify idempotence, restored missing entries, and no activation on conflicts, stale packages, or invalid objects. Verify the unchanged OpenAPI manifest and asset behavior, including matching-ETag `304`, immutable caching, non-cacheable `503`, and GET-only routing.

## 2. Persist shopping provenance and archive removals

- [x] 2.1 Add the additive shopping migration for creation audit, optional catalog context, and a private archive. Verify that existing text and timestamps survive and legacy creators stay unknown.
- [x] 2.2 Capture trusted account/time, optional client context, the latest compatible manifest revision, and verified availability against both revisions on create. Exercise the OpenAPI examples for legacy and catalog-aware clients and the audit decision table, including partially malformed context, independent revision capture, both outcomes for a known draft with no match, and no fallback match when the draft revision is unknown. Verify product versus quantity outcomes, alias reassignment, manual matching versus selection, and unchanged legacy responses and access rules.
- [x] 2.3 Archive full rows transactionally on direct removal and cart deletion. Verify original data, creator/remover IDs, removal cause, bulk deletion, retry without duplicate archive rows, cross-space denial, and rollback of live deletion if archival fails.

## 3. Rehearse and release on `calcifer-cloud`

- [x] 3.1 Rehearse recovery on disposable PostgreSQL with the verified image and Git history: restore registry/lookup and audit, rehearse the maintenance and database fences, and prove a higher-revision content rollback after restoring a database older than the published predecessor. Missing predecessor evidence must stop release.
- [x] 3.2 Record offline render evidence for inactive `backend/catalog-image-release` and `backend/catalog-maintenance`: GET-only catalog routing, `Recreate`, no pod template changes from the release component, preservation of existing routes, and no new catalog volume, egress, issuer, or `calcifer-home` changes. Record the approved private archive without scheduled expiry or purge, and verify a recent isolated Cloud backup restore before requesting activation.
- [x] 3.3 Require passing evidence from `align-hibi-shopping-catalog-integration` for the candidate and explicit production approval. Publish via the existing workflow and record source and verified `linux/amd64` digest. Fence first activation or any different revision, then promote the digest through the existing Cloud overlay. Verify migrations, reconciliation, and readiness before reopening traffic.
- [x] 3.4 Verify live HTTPS manifest, ETag and asset hashes, plus existing localization and protected Shopping. Record sanitized acceptance and forward-recovery evidence. Use isolated fixture mutations unless a production probe is separately approved. Confirm no APK release.

- [x] 3.5 Close the recovery gap found during final verification. Publish and verify a corrected backend image with the exact same revision-1 manifest and assets. Rehearse partial registry recovery with that digest on disposable PostgreSQL, obtain operator approval before promotion, and repeat the read-only HTTPS acceptance after rollout.

The [image integration evidence](../2026-12-10-align-hibi-shopping-catalog-integration/evidence.md) records the passing local cutover, database fence, recovery and mount-free Cloud render. The [Cloud approval record](operator-approval.md) documents the initial activation and live checks, and the [corrected image acceptance](operator-approval.md#corrected-image-promotion-and-live-acceptance-35) records the follow-up promotion and verification.
