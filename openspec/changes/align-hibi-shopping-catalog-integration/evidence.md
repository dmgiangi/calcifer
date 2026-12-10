# Hibi shopping catalog integration evidence

## Image-bundled candidate: local PASS

`python3 -B tests/hibi_shopping_catalog_integration.py` packaged real source bundles, started separate instances with read-only-style image directories against disposable PostgreSQL, and verified manifest bytes, `304`, retained assets, audit and archive. It rejected an invalid bundle, missing predecessor, removed history, revision reuse, multiple new revisions, and stale, conflicting or corrupt startup packages. A forced DB error during registration left the pre-upgrade registry intact. Starting the latest package on an older backup restored the exact registry and manifest; a separate restore preserved the archive and both actors. The earlier image was never used as a new release baseline. Both named OpenAPI checks and the Rust PostgreSQL contract suite passed separately.

| Local input | Identity |
| --- | --- |
| Source-input fingerprint (worktree) | `5fbf8be346af665bf703322737d88753fad4b644dfc8fbfee9c54c62e2f3b6c3` |
| Integration harness SHA-256 | `13c25a861564023aa9b85de12f23015ba0cd842e9c9a78c5d94a2bb1d34cc18b` |
| Debug executable SHA-256 | `ab3f13eb8c76783e9eac331165496d1790dbeaa1493da45240ba4b51f95ad085` |
| PostgreSQL fixture | `sha256:301bcb60b8a3ee4ab7e147932723e3abd1cef53516ce5210b39fd9fe5e3602ae` |
| Initial manifest (revision 1) SHA-256 | `6c28631220e38695c8b8701c5ad932288ea5340d72655b471ac82a7508f984eb` |
| Banane manifest (revision 2) SHA-256 | `4841eac5e1aea45528129c73f1f74a32c0de7371cb814ed8ec5f7bb507051322` |
| Iconless manifest (revision 3) SHA-256 | `9570fe12dd24c606445f4ecd0e35c76169649129a58755929b501a2c273f6da8` |
| Rollback manifest (revision 4) SHA-256 | `7334a724b95f20c408af4174c9121979e5c04c14ea0b7d096c498d1c2166374c` |

The `linux/amd64` locally built Docker image (local ID `sha256:8d13139a7f936f979f148df29b6d4b0d5d4dc3e35bca4b0935adf803e68b215f`, not a deployment pin) passed `smoke-image.sh` as UID/GID 10001 with a read-only root and no catalog mount. Offline `rehearse-catalog-recovery.py --render-only` confirmed GET-only catalog routing, `Recreate`, maintenance patch order, and no new catalog storage or pod changes. The verified `.1` image was resolved read-only; its localization source comparison and revision-1 bootstrap pack passed. No registry publication, live Kubernetes operation, or APK release was made. Repeat release checks on the exact reviewed commit and candidate digest.

## Disposable cutover and recovery rehearsal

`python3 -B app/hibi/backend/rehearse-catalog-recovery.py --candidate-image sha256:8d13139a7f936f979f148df29b6d4b0d5d4dc3e35bca4b0935adf803e68b215f` passed. The harness used locally cached `linux/amd64` nonroot images with read-only root filesystems and no catalog mount, real rendered release and maintenance match rules, local TLS via Traefik, and a disposable PostgreSQL restored by a separate administrator. The old image accepted a fixture write before maintenance; Traefik then denied Shopping writes while preserving reads, and database `CONNECT` revocation plus session drain blocked direct old-backend writes. The candidate migrated forward, preserved legacy data, and archived complete audited records. The backup role could dump the archive but could not write it.

| Input | Identity |
| --- | --- |
| Legacy image (current Cloud pin, run only locally) | `sha256:7b8782e8de5498ed584ed85254b6bc922dcab9b33d7d88dc3382d33c28c724b0` |
| Revision 1 candidate (local) | `sha256:8d13139a7f936f979f148df29b6d4b0d5d4dc3e35bca4b0935adf803e68b215f` |
| Revision 2 fixture successor (local) | `sha256:5594092f90eda1f0aef6c656a668c08bf7bfddbb0b0ccdd37558231022ddff99` |
| Revision 3 fixture content rollback (local) | `sha256:10c8bbc1ed209f2c734318fd9b2ea6112f5747b472871c4eae6f4a79cd336bbb` |
| Rehearsal harness SHA-256 | `cffcbf43ebf2a6bdbdb19c7eaf4e1b26abaf503bfa0d97404d632aefe651a2df` |

After revision 2 was served over fixture TLS, a separate database was restored to revision 1. The real packer refused to build without the predecessor manifests. Given those manifests copied from the revision 2 image, revision 3 restored the revision 1 contents without rebinding either earlier revision. Startup reconstructed the exact registry and lookups; the archive and ledger matched, historical assets remained available, and the pre-audit image refused the migrated ledger. No production backup was read or restored and no active manifest or Flux pin was changed. This satisfies the disposable rehearsal, not the live backup or approval gates.

## Historical filesystem result

**Historical PASS only.** This does not verify the image-bundled candidate or authorize promotion. The catalog module matched the recorded HEAD; backend source and migrations included uncommitted changes, so HEAD alone does not identify that candidate. No Cloud resources, production credentials, or production images were used.

### Historical commands and fixture

These commands describe the fingerprinted historical inputs below, not a reproduction recipe for the current checkout.

1. `python3 tests/hibi_shopping_catalog_integration.py` built with `cargo build --offline --locked --bin hibi-backend`, copied and fingerprinted the backend, and used the same historical executable for the router and publisher. Docker used `--pull=never`. The report omitted fixture IDs, keys, tokens, and item data.
2. `python3 -m unittest discover -s app/hibi/shopping-catalog -p test_validate.py` passed 13 tests.
3. `openspec validate align-hibi-shopping-catalog-integration --strict` passed for the historical artifact. This change deliberately has no spec deltas.

The harness used disposable PostgreSQL on tmpfs, a private Unix socket, loopback HTTP, and a temporary filesystem object store with the counter initially set to 40. Identities and bundle variants were synthetic. SQL seeded the second membership and inspected registry and audit state. The harness cleaned up its own fixture on exit.

## Tested candidate identity

| Input | Value |
| --- | --- |
| Git HEAD | `eaaf77f18a501051b8ebba68474e790a1e3c2630` |
| Worktree input-map SHA-256 | `6e8626da1f01f65d512bb0b8c12ec910092d6bf09d97525ab169eed018e037db` |
| Local backend executable SHA-256 | `ef70f4e29dbc98609ab257adcc126608687da083d0702569b706d73838da49fd` |
| Integration harness SHA-256 | `60636160cc7bd136b680b0569282dcf6db24e4f66b72242182fb8baa5c040191` |
| Catalog validator SHA-256 | `64b88075317170dacfd521479b648e2f3df15300e77134ffd02fa337bc75784e` |
| PostgreSQL 16.8 local image ID (`linux/amd64`) | `sha256:301bcb60b8a3ee4ab7e147932723e3abd1cef53516ce5210b39fd9fe5e3602ae` |
| Tools | Rust/Cargo 1.100.0, Python 3.12.3, OpenSSL 3.0.13, OpenSpec 1.13.1 |

The input map covers backend Rust source and migrations, Cargo manifest/lockfile and build/toolchain files, embedded Android localization JSON, and the catalog payload/validator. The harness compares HEAD and input/harness fingerprints before and after the run and verifies that the copied executable did not change. The aggregate hash is over the compact, sorted JSON mapping of repository-relative paths to SHA-256 hex digests (UTF-8, no newline). These inputs differ from HEAD (paths relative to `app/hibi/backend`):

| State | File | SHA-256 |
| --- | --- | --- |
| Untracked | `migrations/4_shopping_catalog.sql` | `8dd04212902a0f47dfee838bdac1f36c26c9db4253a5ebeb8124e93cda62311d` |
| Untracked | `migrations/5_shopping_audit.sql` | `4ff1c4ea944974964272f128b70fc39a6b93e89f7b6af5f3dd6e72db1ef2ad0e` |
| Modified | `src/api/shopping.rs` | `eb94f9e0dd582886b70be3a6602d337495ee90ef95cf490d5435e62e2b0d30f9` |
| Modified | `src/api/tests/shopping_contract.rs` (test only) | `044572da3f001db95cf54ce348cbf4b3d551f1b3db9da500c47c0f4ac47f85eb` |
| Modified | `src/catalog.rs` | `22fff8f43e69043a4d89d4be0f52556937899434250edb0e60c28d24957a3cd9` |
| Modified | `src/database.rs` | `7c2e96d99bb392c27f20b5a76498051b6075aaa8aed5be16eb6e06ee88add3b8` |
| Modified | `src/main.rs` | `d72122952abbb53d3d8fb032c8ec07346ccbdc581f513d49de5dd0684c0e94ff` |
| Untracked | `src/shopping_catalog.rs` | `22cc1007b96998214587e89e85ced0fac67a539e090bc69acef4ea7c1ad1aca5` |
| Untracked | `src/shopping_catalog/audit.rs` | `4020902613c0533b27707588b53fad62169195f354108784993ecbc84cfd42c4` |
| Untracked | `src/shopping_catalog/publish.rs` | `e682b6550cbf25222df328b65e5bc89888a324a9427751e341eb93e484782bf9` |

## Publication results

Bundle hashes use the same path-to-digest encoding as the input map, with paths relative to the bundle root. Manifest hashes are over the exact HTTP response bytes.

| Candidate | Revision | Bundle SHA-256 | Manifest SHA-256 |
| --- | ---: | --- | --- |
| Checked-in bundle | 41 | `1acda884ac24013178fb11d500c068bceb82e9d30fa1e1a0592e80013300fb94` | `0a61f483cf68858edf5fd77a00efd7d36fea687b7ad99112d42cdbd5e5a467b5` |
| Banane | 42 | `11ec92e85d78c56b571f4789e23a8f69208b035a58683337c5b568749a481e05` | `565ed9ab250499073613604d9e82fb9339a5fd4dd05d1977cb53fad2a6c99a82` |
| Iconless | 43 | `545d28f8931396b084432a51e586d1bc898a9b84bbadfa64689f70910b5d38e5` | `cae1a65d89180b9d1a241e8afa3d155560ec550e1bba25fe6e6c20f655c9cc0b` |
| Invalid (missing required translation) | Rejected; active stayed 43 | `87b6b884674bc350930ac1848a4b9bede88029b63daeca0a2da7abef7ab04cda` | Unchanged from 43 |
| Content rollback | 44 | `1acda884ac24013178fb11d500c068bceb82e9d30fa1e1a0592e80013300fb94` | `4b5bbd2048556e7eeb2da6d781a2989e03877d264dd11387b1459664719bede3` |

- Every manifest entry hashed the exact source bytes, which also matched the stored object and digest-route response. All three JSON digests changed from 41 to 42. The SVG kept SHA-256 `6342abd04ac38f55cdd841da3c18e0b2255f060797da709c82c3cbcdef9f4f22`.
- The current ETag returned a bodyless `304` with the same ETag/cache policy; stale ETags returned `200` with the new bytes and tag. The iconless manifest had exactly three JSON paths; its source had no icon references or `icons/` directory.
- The standalone validator and the publisher rejected the invalid candidate; active bytes/ETag, registry, revision bound and object keys stayed unchanged. Rollback reused canonical object keys under a higher revision; earlier Banane digests still served their original bytes.

## Provenance and archival results

These are the checked rows of the [audit decision table](../archive/2026-12-10-agree-hibi-shopping-catalog-contracts/design.md#audit-decision-table). Creates ran while revision 42 was active. Confirmed text and note remained unchanged, and audit fields did not leak into the HTTP item representation.

| Decision-table case | Reported / server revision | Draft → server product | Draft → server quantity | Quantity source |
| --- | --- | --- | --- | --- |
| Known draft, newly available Banane | 41 / 42 | absent → present | not_applicable → present | manual |
| Typed quantity matching a preset | 41 / 42 | present → present | present → present | manual |
| Legacy write, context missing | none / none | unknown → unknown | unknown → unknown | none recorded |
| Malformed context with valid revision and format | 41 / 42 | unknown → unknown | unknown → unknown | none recorded |
| Valid context, unknown draft | unknown revision retained / 42 | unknown → unknown (no fallback) | unknown → unknown | manual |

After iconless publication and rollback, stored audit rows still exactly matched their insertion snapshots. Direct deletion hid one row from active reads; deleting the parent cart hid the rest. Archive rows preserved every original field, with the distinct creator and remover, removal cause, space, and valid removal time.

## Promotion handoff

The historical run found no material backend defects in the tested cases. Promotion requires fresh multi-start alignment evidence tied to the image-bundled candidate and verified image digest. This local executable is not a deploy pin, and the historical run does not certify image packaging, database recovery, ingress, or Cloud readiness.
