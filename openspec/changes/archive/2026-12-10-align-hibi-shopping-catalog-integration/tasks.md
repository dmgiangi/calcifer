# Tasks

## 1. Historical filesystem integration

- [x] 1.1 Prepare a disposable PostgreSQL and object-storage verification harness. After both local implementation handoffs, run the real validator and publisher on the checked-in bundle and on a temporary Banane revision. Verify two publications on one backend, exact bytes, unchanged SVG digest, changed JSON digests and `304` for a current manifest ETag.
- [x] 1.2 Publish a temporary valid bundle with no icon references or `icons/` directory through the real validator and publisher; verify its manifest lists only the product file and two locale files. Verify an invalid bundle leaves the active revision untouched and a content rollback republishes prior files under a higher revision. Do not release or write infrastructure outside the fixture environment.

## 2. Historical filesystem provenance and evidence

- [x] 2.1 With synthetic accounts, verify a saved `Banane` item is absent in a known client revision and present in the server revision, a manually typed preset remains marked manual, and a legacy write is accepted with unknown context. Verify a malformed context object preserves independently valid revision information, and an unknown draft revision does not trigger a fallback match on the server; use the contract's decision table. Verify direct and cart removal preserve full records and distinct creator/remover audit in the archive while hiding removed rows from active reads.
- [x] 2.2 Record reproducible checks and sanitized evidence for the tested source revision(s) and manifest digests; report failures to the owning development changes and rerun on fixes. Confirm that the evidence is available to gate the backend promotion; do not deploy in this change.

## 3. Verify the image-bundled candidate

- [x] 3.1 Update `tests/hibi_shopping_catalog_integration.py` for multiple backend starts using separately packed image-directory fixtures on the same disposable PostgreSQL. Exercise the real validator, checked-in bundle, Banane, iconless, and higher-revision content rollback. Verify exact manifests and asset bytes, shared SVG, retained historical digests, ETag behavior, and that an invalid package cannot start or activate a revision.
- [x] 3.2 Repeat the existing OpenAPI, provenance, and archive cases against the new startup path, including comparison against a historical draft revision, legacy and malformed context, and unchanged audit after later starts. Record sanitized candidate, package, and fixture identities and results. No Cloud activity or APK release.

[Archive verification](evidence.md#archive-verification-2026-12-10) records the local rerun and links the companion Cloud acceptance. The [integration evidence](evidence.md) preserves the pre-release image-bundled run separately from the historical filesystem run.
