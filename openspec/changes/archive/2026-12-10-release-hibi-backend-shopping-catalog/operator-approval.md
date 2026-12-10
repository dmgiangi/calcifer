# Cloud operator approval and activation record

**Cloud activation completed during the approved maintenance window on 2026-12-10.** The catalog is packaged in the active backend image. The operator approved publication, temporary Shopping write fencing, database connection fencing and migration, and digest promotion. No production data restore, application mutation probe, issuer/Home change, or APK release was authorized or performed.

## Proposed configuration

- Reuse the existing `clusters/calcifer-cloud/apps/hibi-shared-spaces-candidate/backend` Cloud overlay and Traefik ingress. Catalog files and manifests are in the image; there is no catalog Azure storage, PVC, new egress, or production publisher CLI. Never attach the historical `backend/catalog-filesystem-rehearsal` component to Flux.
- Keep the manifest and asset routes GET-only, preserve time/localization/App Links constraints, and exclude health and OAuth callbacks. Hibi continues authorizing protected Shopping endpoints.
- The inactive `backend/catalog-image-release` component restricts catalog routes to GET and sets the Deployment strategy to `Recreate` without changing the pod template. Review it offline alongside `backend/catalog-maintenance`, which withdraws catalog discovery and assets and fences non-GET Shopping traffic. This edge fence does not replace the database revocation and drain in the [runbook](../../../../app/hibi/backend/OPERATIONS.md#cutover-rollback-and-recovery) for first cutover.
- Reuse `.github/workflows/publish-hibi-backend.yaml` and its immutable tag chain. Require the actual digest-pinned predecessor and a smoke of the exact candidate. Publication to GHCR does not activate Cloud. Activation is by startup reconciliation on the approved digest, not an operator command.

## Approvals and evidence, in order

| Gate | Exact next approval or evidence to record |
| --- | --- |
| Catalog recovery | The initial rehearsal passed with the cached legacy digest, the local image-bundled candidate, and disposable PostgreSQL and Traefik. [Rehearsal evidence](../2026-12-10-align-hibi-shopping-catalog-integration/evidence.md#disposable-cutover-and-recovery-rehearsal) records the image identities, both fences, and the release gate after a restore. The later partial-restore regression is recorded below. |
| Archive and backups | Approved scope: archive removed items privately, without scheduled expiry or purge in this release. The application schema owner writes the archive; the existing backup role can dump it but not write it. Recovery uses the existing authorized operator procedure. No new access grants, member-facing archive, or purge endpoint. Existing rotation of seven encrypted daily snapshots is unchanged and does not expire live archive rows. |
| Offline Cloud render | Passed for the inactive `catalog-image-release` and `catalog-maintenance` components: catalog GET-only, `Recreate`, unchanged pod template and network policy, existing route protections, and no catalog volume. No active Cloud or Home overlay changed. |
| Recent Cloud backup | **Pre-migration restore passed.** Read-only CronJob status showed success at `2026-12-10T02:30:11Z`. On 2026-12-10 the temporary Job `hibi-restore-check-cadf9c2f` completed after verifying a less-than-24-hour Hibi snapshot: Restic data verification, archive SHA-256 check, restored SQLx ledger `1,2,3`, Shopping tables and their relationship, and read-only backup role. Repeat if the restore evidence is stale by activation. The post-migration restore with archive and registry is a separate check. |
| Activation and HTTPS acceptance | Passed for tasks 3.3, 3.4, and 3.5; see the production records below. |

## Backup verification scope for 3.2

- Verified Restic snapshot: `a5bb2974579922d16ca693789e432826c4022ed692fa5dc3d1ed4f74562f8327`.
- Verified dump SHA-256: `05cd6c9fd5e942407c859356bd29391db9c16c36ed2cc0e64adfecfc8a15b52c`.
- The authorized check reused the existing Secret references without inspecting or exporting their values. Restic used only lock-free `snapshots` and `restore --verify` via the existing Azure-restricted proxy. The temporary network policies gave the restore Pod only the proxy and DNS paths. No backup operation wrote to the repository.
- The restore used a separate PostgreSQL in the same disposable Pod, listening only on a Unix socket. Decrypted files and PostgreSQL data stayed in memory-backed temporary volumes. Only the fixed verification report was collected; no row contents or credentials left the Pod. The Job, Pod and both temporary NetworkPolicies were verified absent after the check.

## Production activation (3.3)

- [Publication workflow 48548130196](https://github.com/dmgiangi/calcifer/actions/runs/48548130196) passed for source `68f3f8580b5848f18a19dc34e517d161c1d19f7b`. Anonymous registry verification confirmed a single `linux/amd64` manifest at `ghcr.io/dmgiangi/hibi-backend@sha256:cdf9571c7287c5ffc557268d617c509690d491ccaf1c45ccd7d97d30e10cfe1d` with that exact source. The disposable cutover and audit rehearsal also passed using that published image.
- The pre-migration backup verification was still under 24 hours old. Commit `0a8c040` activated maintenance; the live rule was verified before database access was revoked. The legacy digest `sha256:7b8782e8de5498ed584ed85254b6bc922dcab9b33d7d88dc3382d33c28c724b0` had no active database sessions and no `CONNECT`. Commit `5586077` pinned the published image at zero replicas; both database access and Shopping ingress stayed fenced while all legacy pods drained. Changing to `Recreate` required atomically replacing the old live strategy object once to clear its defaulted `rollingUpdate` field; Flux then accepted the Git configuration.
- With no legacy workload remaining, PostgreSQL `CONNECT` was restored and commit `eab74c2` started the new digest behind maintenance. The ready pod ran that exact image, SQLx migrations `1,2,3,4,5` were successful, Shopping table counts matched the fenced baseline, the archive remained readable but not writable by the backup role, and catalog revision `1` registered four assets. The pod's manifest bytes matched SHA-256 `6c28631220e38695c8b8701c5ad932288ea5340d72655b471ac82a7508f984eb`.
- Commit `ab0bd96e3dbed6aa774ac58721354f15ffcb213e` restored Shopping routing and exposed GET-only catalog routes. Flux applied it, the public HTTPS manifest matched the same digest, and unauthenticated spaces access returned `401`. No production shopping writes were used as probes.
- Recovery target: keep the verified auditing digest and use forward recovery. Restore earlier catalog contents only in a new higher revision behind maintenance. The pre-audit digest is not an allowed rollback after migration.

## Live HTTPS acceptance (3.4)

Passed on 2026-12-10 using normal HTTPS certificate validation and no production writes. Flux `hibi` was Ready; the ready pod was running the exact published digest `sha256:cdf9571c7287c5ffc557268d617c509690d491ccaf1c45ccd7d97d30e10cfe1d`.

| Check | Observed result |
| --- | --- |
| Shopping catalog manifest | Revision `1`, format `1`, `200`, exact SHA-256 `6c28631220e38695c8b8701c5ad932288ea5340d72655b471ac82a7508f984eb`. Matching ETag returned bodyless `304`; a stale ETag returned the same manifest with `200`. |
| All four catalog assets | Exact original bytes and manifest SHA-256 for product JSON, both locale JSON files, and the bread SVG; expected JSON/SVG content types, `nosniff`, and immutable caching. The edge denied HEAD on manifest and asset routes. |
| Catalog errors | Missing selector `400`; unsupported format and unknown hash `404`. Each returned the defined error code with `no-store`. |
| Existing routes | Italian and English Android localization matched source bytes and both revalidated to `304`; unauthenticated Shopping, spaces and time returned `401`; App Links returned `200`; health and OAuth callback remained private (`404`). |
| Mutation and forward recovery | No production mutation probe. Audit, archive and forward recovery passed in the isolated rehearsal against this exact published image. Never restore the pre-audit digest; republish earlier catalog bytes under a higher revision when needed. |
| APK and backup | The release workflow had only a backend publication job; no APK was built or published as part of this rollout. The scheduled post-migration backup and a subsequent isolated restore to verify the new archive and registry are follow-up operational checks, not part of this read-only HTTPS acceptance. |

## Final verification: recovery gap

With the active digest on disposable PostgreSQL, preserving the manifest row while removing an asset registration and its audit lookup left startup healthy, but the listed asset returned `404` and the lookup remained missing. This failure was reproduced only in the fixture; the initial read-only production acceptance above remains valid for the intact registry.

The fix restores missing registry rows from the verified package in one transaction, rejects conflicting registrations without partial changes, and delays listening until reconciliation succeeds.

### Corrected image verification (3.5, pre-promotion)

- [Publication workflow 48559380768](https://github.com/dmgiangi/calcifer/actions/runs/48559380768) passed for `0.1.0-android-localization.3`, built from `e92f59745773d872baf98a727bdf038539e12fba`. Anonymous GHCR verification confirmed the single `linux/amd64` image `ghcr.io/dmgiangi/hibi-backend@sha256:b818c33f617c5ae3eb37c8acb86754cae14c33f0fe0a93de337e53d08ecc63d1`, with matching source and version labels.
- The extracted revision-1 manifest retained its exact SHA-256 `6c28631220e38695c8b8701c5ad932288ea5340d72655b471ac82a7508f984eb`; all four packaged assets matched their registered SHA-256 values and the source bytes.
- The disposable PostgreSQL and Traefik rehearsal ran against that exact published image. A conflicting registration stopped startup without changing the registry. Once the conflict was removed, startup rebuilt the missing asset registration and lookup exactly, the manifest and assets were served over fixture HTTPS, and the Shopping archive was unchanged. The older-backup recovery, both fences, and higher-revision rollback rehearsal also passed.
- This rehearsal did not mutate or deploy to Cloud. No APK was published.

### Corrected image promotion and live acceptance (3.5)

- On 2026-12-10 the operator approved promotion of the verified `.3` candidate. The recorded isolated restore was still less than 24 hours old. Commit `68074c314d776c6678c0b45615165d4e94672c60` changed only the `calcifer-cloud` backend image pin. No catalog revision, schema migration, route, or database grant changed; the existing `Recreate` strategy replaced `.2` before starting `.3`.
- Flux reported Ready at the promotion commit; exactly one Ready backend pod ran `sha256:b818c33f617c5ae3eb37c8acb86754cae14c33f0fe0a93de337e53d08ecc63d1`. Startup must finish migrations and catalog reconciliation before serving HTTP.
- Live HTTPS repeated the exact revision-1 manifest hash, bodyless `304` on matching ETag, `200` on stale ETag, and byte-for-byte and SHA-256 verification of all four assets. Media types, immutable asset caching, GET-only limits, and the catalog error responses matched the initial acceptance. Both Android locale responses matched source bytes and returned `304` when revalidated; anonymous Shopping, spaces, and time returned `401`; App Links returned `200`; health and the OAuth callback stayed private.
- No live data restore or production Shopping mutation probe was performed. The isolated test is the evidence for mutation and partial-restore recovery. Keep the corrected auditing digest for forward recovery. The scheduled post-migration backup restore remains a separate operational check.
