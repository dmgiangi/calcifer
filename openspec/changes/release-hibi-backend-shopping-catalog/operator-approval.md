# Cloud operator approval packet — offline draft

**Image publication approved; Cloud maintenance window pending.** Git and read-only image bundling is approved as the catalog design. An authorized disposable backup restore ran on `calcifer-cloud`; its temporary Job, Pod and NetworkPolicies were removed. No persistent Cloud resource, credential, backup, Flux path, deployment pin, production database, or issuer/Home setting was changed. Publication does not authorize changing the production pin, a production data restore, or production write probes.

## Proposed configuration

- Reuse the existing `clusters/calcifer-cloud/apps/hibi-shared-spaces-candidate/backend` Cloud overlay and Traefik ingress. Catalog files and manifests are in the image; there is no catalog Azure storage, PVC, new egress, or production publisher CLI. Never attach the historical `backend/catalog-filesystem-rehearsal` component to Flux.
- Keep the manifest and asset routes GET-only, preserve time/localization/App Links constraints, and exclude health and OAuth callbacks. Hibi continues authorizing protected Shopping endpoints.
- The inactive `backend/catalog-image-release` component restricts catalog routes to GET and sets the Deployment strategy to `Recreate` without changing the pod template. Review it offline alongside `backend/catalog-maintenance`, which withdraws catalog discovery and assets and fences non-GET Shopping traffic. This edge fence does not replace the database revocation and drain in the [runbook](../../../app/hibi/backend/OPERATIONS.md#cutover-rollback-and-recovery) for first cutover.
- Reuse `.github/workflows/publish-hibi-backend.yaml` and its immutable tag chain. Require the actual digest-pinned predecessor and a smoke of the exact candidate. Publication to GHCR does not activate Cloud. Activation is by startup reconciliation on the approved digest, not an operator command.

## Approvals and evidence, in order

| Gate | Exact next approval or evidence to record |
| --- | --- |
| Catalog recovery | Passed with the cached legacy digest, the local image-bundled candidate, and disposable PostgreSQL and Traefik. [Rehearsal evidence](../align-hibi-shopping-catalog-integration/evidence.md#disposable-cutover-and-recovery-rehearsal) records the image identities, both fences, and the release gate after a restore. Rerun if release inputs change. |
| Archive and backups | Approved scope: archive removed items privately, without scheduled expiry or purge in this release. The application schema owner writes the archive; the existing backup role can dump it but not write it. Recovery uses the existing authorized operator procedure. No new access grants, member-facing archive, or purge endpoint. Existing rotation of seven encrypted daily snapshots is unchanged and does not expire live archive rows. |
| Offline Cloud render | Passed for the inactive `catalog-image-release` and `catalog-maintenance` components: catalog GET-only, `Recreate`, unchanged pod template and network policy, existing route protections, and no catalog volume. No active Cloud or Home overlay changed. |
| Recent Cloud backup | **Pre-migration restore passed.** Read-only CronJob status showed success at `2026-12-10T02:30:11Z`. On 2026-12-10 the temporary Job `hibi-restore-check-cadf9c2f` completed after verifying a less-than-24-hour Hibi snapshot: Restic data verification, archive SHA-256 check, restored SQLx ledger `1,2,3`, Shopping tables and their relationship, and read-only backup role. Repeat if the restore evidence is stale by activation. The post-migration restore with archive and registry is a separate check. |
| Activation | Require alignment on the same candidate and explicitly authorize workflow dispatch, a maintenance window, the connection fence, digest promotion, and migration and activation checks. Record the verified `linux/amd64` digest and source, previous pin, fixture evidence, and recovery target. No production data restore, mutation probe, issuer/Home change, or APK release is authorized. |

## Backup verification scope for 3.2

- Verified Restic snapshot: `a5bb2974579922d16ca693789e432826c4022ed692fa5dc3d1ed4f74562f8327`.
- Verified dump SHA-256: `05cd6c9fd5e942407c859356bd29391db9c16c36ed2cc0e64adfecfc8a15b52c`.
- The authorized check reused the existing Secret references without inspecting or exporting their values. Restic used only lock-free `snapshots` and `restore --verify` via the existing Azure-restricted proxy. The temporary network policies gave the restore Pod only the proxy and DNS paths. No backup operation wrote to the repository.
- The restore used a separate PostgreSQL in the same disposable Pod, listening only on a Unix socket. Decrypted files and PostgreSQL data stayed in memory-backed temporary volumes. Only the fixed verification report was collected; no row contents or credentials left the Pod. The Job, Pod and both temporary NetworkPolicies were verified absent after the check.

After approval, fence first activation and any later catalog revision change. Drain old backends and, at first cutover, revoke and drain database access for non-auditing workloads. Promote the digest behind maintenance; verify migrations, reconciliation, readiness, and isolated audit behavior before reopening. Verify HTTPS discovery, `304`, file hashes, localization, and protected Shopping. Restore earlier catalog content only in a new higher revision. Never reopen writes on a pre-audit image.
