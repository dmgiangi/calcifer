# Design

## Context

Hibi Shopping uses a shared PostgreSQL database and validates active space membership before writes. Cart deletion currently cascades to its active items. The `hibi-shopping-catalog-contracts` specification owns the bundle and behavior; `app/hibi/contracts/openapi.yaml` owns the HTTP representation. The separate `define-hibi-shopping-catalog` change implements the on-disk data and offline validation. The live Hibi Flux Kustomization on `calcifer-cloud` uses the `apps/hibi-shared-spaces-candidate/backend` overlay; backend startup runs embedded SQLx migrations before readiness.

## Goals / Non-Goals

**Goals:** Release small catalog updates with immutable backend images, independently of Android releases. Preserve shopping audit in PostgreSQL and rehearse a rollback that retains data.

**Non-Goals:** An Android updater or APK release, a catalog editing service or generator, member-facing archive access or restore, and collection of free-text names as a separate analytics dataset.

## Decisions

### Package the current and historical catalog in the backend image

The current source bundle lives in `app/hibi/shopping-catalog/`, with its revision in `revision.txt`. Keep earlier full source bundles in `app/hibi/shopping-catalog/history/<revision>/` as needed to reproduce every previously released manifest. From the repository root run `python3 app/hibi/backend/pack-shopping-catalog.py --output app/hibi/backend/target/shopping-catalog-image`. The packer uses the standalone validator on each bundle, generates deterministic manifest bytes and stores each SHA-256-addressed object once across revisions. Copy that output into the read-only image. No catalog Azure storage, PVC, writable cache, new dependency, or production operator CLI is needed.

### Gate release on the actual published predecessor

Extend the existing manual image workflow and immutable `0.1.0-android-localization.N` chain; keep the Android localization checks. The first shopping package is `.2` and requires the verified `.1` legacy predecessor with no shopping package. This exception applies only to that transition. For a new tag, resolve the immediately preceding published tag, verify its provenance, and examine its actual package by immutable manifest digest. Do not substitute Git alone, the deployed digest, a restored database, or an operator-supplied baseline. A rerun of an existing tag must not overwrite it.

Require every baseline manifest to be present with exact bytes and its referenced objects to verify. A changed catalog needs a current revision strictly greater than the predecessor's current revision; an unchanged catalog in a backend-only candidate may keep the same revision only with exact manifest and object bytes. Missing, unreadable, or inconsistent baseline evidence fails closed. A database restore does not change this comparison or the highest published revision.

### Reconcile before serving, and preserve the HTTP contract

After SQLx migrations and before serving HTTP, validate the image manifests and objects, then reconcile the PostgreSQL registry and per-revision audit lookup transactionally under a PostgreSQL advisory lock. Register or reconstruct missing data only from the verified package; a conflicting registry entry or a newer registered revision than the package supports blocks startup. Partial reconciliation must not activate anything. Ordinary startup against matching data is idempotent. The image supplies bytes; PostgreSQL preserves shopping data, audit snapshots, and the registry/lookup for comparing product IDs, aliases, and quantity presets. No production publishing command runs separately from startup.

Preserve OpenAPI's GET-only discovery and asset behavior: select the latest compatible registered manifest for the requested format, check referenced assets before returning `200` or a bodyless `304`, and serve only verified registered digests with immutable caching. Keep the non-cacheable `503` for unavailable registered data, including a conditional request, and never substitute an incompatible manifest. Unknown older comparison data remains unknown and does not block a valid Shopping write.

### Keep confirmed text and represent catalog comparisons separately

Accept optional shopping-create context defined in OpenAPI, bound to the draft revision rather than any later client cache update. Capture independently valid revision information in the item transaction even if other context is malformed, as specified by the contracts change. Store usable reported origin, any unambiguously resolved product/quantity and both comparison outcomes as typed data linked to the item. Keep the existing payload and response shape. Missing or malformed context does not make a valid write fail.

Use the matching, unit normalization, and outcome rules from `hibi-shopping-catalog-contracts`. In particular, a resolved client product ID stays the comparison target on the server revision even when an alias is reassigned. Preserve outcomes from both revisions as an insertion-time snapshot; neither later catalog changes nor changes to matching rules rewrite them.

### Archive the full record in the removal transaction

Use an additive migration for creation audit, optional catalog context, and a private archive. Derive the actor account ID from the verified session and active-space authorization; timestamps are assigned by the server. Keep existing creation times and allow unknown authors on pre-migration records. Capture the item, its original item/cart/space IDs and its complete audit/context, plus remover, time and cause. Use an explicit backend transactional archive-and-remove path for direct removal and parent cart removal. Archive children before the existing cart cascade can erase them. The retained archive must not cascade when its live item, cart or actor disappears. Duplicate removals must not produce a second archive row for the same original item. Keep internal access and retention controls separate from active shopping queries and public delivery.

## Risks / Trade-offs

- **A new catalog needs an image deployment** → This is acceptable for the small catalog. Retained manifests and shared objects keep client downloads incremental.
- **Mixed revisions or stale restores can misstate what was available** → Fence first activation and revision changes, reconcile atomically before serving requests, and compare release candidates against the published image chain even after a database restore.
- **Existing apps or cached revisions may lag** → Keep legacy text writes working, distinguish unknown from absent, and keep a compatible publication independently of newer formats.
- **The archive includes user content and stable account IDs** → Keep it private under the existing backend, backup and recovery roles, with no scheduled expiry or purge in this release. Preserve encrypted backup rotation and do not expose archive routes or log names, notes, raw audit rows, or credentials.
- **Old images may not start after a SQLx migration or may bypass the new audit** → Prove rollback compatibility on a restored disposable database. Fence shopping writes during cutover or recovery when a non-auditing image could receive them; prefer a forward fix if the prior image is incompatible. Never reverse the migration or reopen writes that bypass archive guarantees just to restore readiness.

## Migration Plan

1. Hand locally verified packaging and startup to `align-hibi-shopping-catalog-integration` without waiting for Cloud. Separately rehearse migration and an isolated PostgreSQL restore with the verified image and Git history. Prove registry/lookup recovery and preserved archive, refusal of a missing baseline, and a new revision above the last published revision even when the restored database is older.
2. Require combined evidence for the candidate, an approved archive policy, a recent isolated Cloud backup restore, and explicit Cloud approval. Do not change the issuer, Home, or the PostgreSQL backup process.
3. After approval, publish the reviewed image using `publish-hibi-backend.yaml` and retain source and manifest digest. Enable the maintenance fence before first activation or any different catalog revision: withdraw catalog routes, block Shopping writes, and drain old backends so different revisions cannot serve together. At first cutover, deny and drain database access for non-auditing backends as well. Promote through the existing digest-pinned Cloud overlay. The inactive `backend/catalog-image-release` component adds GET-only catalog routing and `Recreate` without modifying the pod template; it does not replace the maintenance fence. Reopen only after ledger, reconciliation, readiness, and applicable audit checks pass. Keep health private and public catalog routes GET-only.
4. Check Flux and readiness, HTTPS manifest/ETags and asset hashes, localization, and protected Shopping. Use an isolated fixture for item mutations unless a production probe was separately approved. Record sanitized evidence; no APK release.
5. Roll back catalog content by rebuilding and deploying a new higher revision containing the earlier good bytes. If no good compatible content exists, keep discovery closed and let clients use bundled or cached data. Roll back backend code by digest only if the rehearsed auditing image carries the same exact current catalog and is schema-compatible; otherwise recover forward. Preserve PostgreSQL and backups. Production restore or destructive action requires separate approval.
