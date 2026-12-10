# Hibi shopping catalog delivery

## Purpose

Distribute complete, reusable versions of Hibi shopping catalog data independently of Android releases, with safe activation and rollback on Cloud.

## ADDED Requirements

### Requirement: Catalog publications are complete and immutable

A catalog update SHALL be validated, bundled from Git into a rebuilt immutable backend image, and activated by deploying that image, without distributing an APK. New publications SHALL strictly increase the revision, distinct from the format version. The release workflow SHALL verify monotonicity and exact historical manifests against the actual immediately preceding release image pinned by digest. Only the verified legacy predecessor of the first shopping image MAY lack a shopping package. A missing, unreadable, or inconsistent baseline SHALL stop release. A backend-only candidate MAY retain the revision only if it preserves the exact catalog bytes. A failed candidate SHALL NOT change any registered publication or replace an existing manifest or asset in place.

#### Scenario: The operator adds bananas without an Android release

- **WHEN** an operator deploys a validated backend image containing a higher catalog revision that adds bananas
- **THEN** the new revision SHALL become discoverable without an APK release, with new hashes only for changed or added files and unchanged hashes for unchanged assets.

#### Scenario: A backend-only candidate changes bytes under the same revision

- **WHEN** a new image tag is proposed with the same catalog revision but different manifest or object bytes
- **THEN** the workflow SHALL reject the candidate before publication.

#### Scenario: A bundle is incomplete

- **WHEN** an image contains a missing or invalid catalog file or cannot reconcile the registry and comparison data under the PostgreSQL advisory lock
- **THEN** the candidate SHALL NOT bind HTTP or advertise its catalog, and SHALL NOT partially activate a revision.

### Requirement: Hibi serves compatible manifests and immutable files over HTTPS

The backend SHALL expose the public read-only catalog operations defined in `app/hibi/contracts/openapi.yaml` on the Hibi HTTPS origin. Discovery SHALL select the latest active publication compatible with the requested format, and a matching conditional request SHALL receive the not-modified response defined in OpenAPI. A client with no compatible publication SHALL be able to keep its existing snapshot; the backend SHALL NOT return an incompatible manifest as a substitute. Only public files from published catalogs SHALL be returned, never private shopping data, archive contents, or publication operations.

#### Scenario: Two clients use different catalog formats

- **WHEN** a client asks for a supported format and a newer publication exists for a different format
- **THEN** the backend SHALL return the latest published revision for the requested format.

#### Scenario: The current manifest is unchanged

- **WHEN** a client presents the matching manifest ETag for its requested format
- **THEN** the backend SHALL return the bodyless not-modified response defined in OpenAPI.

### Requirement: The shopping catalog backend is released and verified on Cloud

The release SHALL deploy the verified `linux/amd64` backend by immutable manifest digest through Hibi's existing `calcifer-cloud` Flux Kustomization, migrate without losing shopping data, and reconcile the catalog against PostgreSQL before binding HTTP. First activation and a change of catalog revision SHALL keep catalog routes and Shopping writes fenced until the candidate is ready and old backends are drained. Production activation SHALL require operator approval, an approved archive access and retention policy, passing combined verification for the candidate, and evidence of backup/restore and rollback rehearsal. The release SHALL preserve existing access controls and HTTP contracts, SHALL NOT require an Android release or change `calcifer-home`, and SHALL NOT require catalog Azure storage, a catalog PVC, a new dependency, or a production publisher CLI.

#### Scenario: The first production catalog is available

- **WHEN** the approved Cloud rollout and initial publication complete
- **THEN** Flux and the backend SHALL be ready, the live manifest and files SHALL match the validated publication, and existing protected Shopping requests SHALL retain their compatibility and authorization behavior.

#### Scenario: A publication needs to be rolled back

- **WHEN** an operator restores the content of an earlier compatible publication
- **THEN** it SHALL be rebuilt and deployed under a new, higher revision without changing historical manifest bytes or deleting shopping audit data.

#### Scenario: An older backup is restored after clients have seen a newer revision

- **WHEN** the operator restores a database snapshot older than a revision already advertised to clients
- **THEN** the next catalog change SHALL use a revision strictly above the highest previously published revision established by the verified image chain, or publication SHALL remain disabled if that baseline cannot be established. A lost registry revision SHALL NOT be rebound to other files or comparison data.
