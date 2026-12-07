# Design

## Context

The Rust backend currently validates Calcifer access tokens locally and has no application database. The Android client already handles browser sign-in and access-token renewal. The Hibi API is deployed only on `calcifer-cloud`; its ingress exposes the protected time route and Android association document, and its NetworkPolicy currently denies egress.

## Goals / Non-Goals

**Goals:** Keep Hibi account IDs stable as login methods evolve, enforce equal space permissions in the API, and ship reproducible schema upgrades with the backend.

**Non-goals:** A new authentication system, new issuer privileges, email as identity, account reconciliation, a pluggable database engine, or automatic provisioning of PostgreSQL infrastructure.

## Decisions

### Put polymorphism at the verified identity boundary

Use a Rust trait, `LoginIdentityProvider`, with one implementation, `CalciferOidc`, wrapping the existing access-token validation. Its output is a verified `(issuer, subject)` identity; token validation still enforces signature, type, issuer, audience, client binding and validity. Neither account provisioning nor space authorization depends on the way Calcifer logs the user in. A different upstream login with the same Calcifer subject requires no Hibi change. Do not add a provider registry, provider-type column, email matching, or a second implementation until there is a concrete need.

Keep identity as typed relational data. Putting login records in a generic JSON envelope would make the required uniqueness and references less direct. The relational model does not prevent adding a provider-specific table or optional JSONB metadata later.

| Table | Key data and constraints |
| --- | --- |
| `accounts` | Internal UUID primary key. No email, raw token, or credential fields. |
| `login_identities` | Non-null issuer and opaque subject, unique as a pair; account foreign key. More than one binding per account is structurally possible but no linking flow exists. |
| `spaces` | Stable UUID primary key, display name, non-unique name comparison key, and creation timestamp. No privilege-bearing owner field. |
| `space_memberships` | One row per period of membership, with its own ID, space and account foreign keys, equal `member` role, `joined_at`, and nullable `left_at`. A PostgreSQL partial unique index on the space/account pair applies only where `left_at` is null. Index active account-to-space listing. |
| `space_invitations` | Space and creator references, unique code digest, issue and expiry timestamps, and redemption or revocation state. Store the accepting account for accepted invitations; store no plaintext code or recipient email. |

Resolve the account on the first authenticated API request that needs it, independent of interactive versus restored sign-in. Use a transaction and the identity uniqueness constraint: a competing insert must roll back the losing provisional account, then read the committed binding. Keep the existing time route free of provisioning side effects.

### Use PostgreSQL and run embedded SQLx migrations at startup

Use a PostgreSQL connection pool and SQL migrations shipped with the Rust image via SQLx. Apply and validate them before starting HTTP service, with PostgreSQL migration locking enabled. Keep applied files immutable and add a migration for each revision; the build must include new migration files even if Rust source did not change. Use a Cloud-provisioned database and a Hibi-scoped role with the necessary schema DDL and data access, not instance administration. Unlike a Flyway Job, this design does not need a second deploy artifact or job ordering. Revisit a separate migration identity only if operations needs to remove DDL from runtime.

### Check names at creation and keep IDs independent of names

Store the display name separately from the stable ID. Compare names after trimming surrounding whitespace and ignoring case, with the same comparison rule for every request. The server rejects creation with a name conflict only if the caller currently belongs to a space with that comparison key. Do not add global name uniqueness: an unrelated space or a previous membership is not a conflict. Invitation acceptance remains based on space ID, so it can grant membership in a distinct space with the same name. The app shows a short identifier or other stable disambiguator for homonyms and always lists and selects them by ID.

### Use equal membership and serialize mutations

Create the space and its first membership in one transaction. Serialize creation and membership changes for the same account using its account row lock, so creation checks a consistent set of active memberships even during concurrent creation, joining, or leaving. Take the account lock before the space lock when both are required. Only rows without `left_at` authorize access. Each leave records `left_at` rather than deleting the membership; every subsequent join starts a separate period without overwriting any previous period. Historical rows retain the account reference but are not returned as current memberships or used as grants.

Serialize mutations for the same space in a consistent lock order, including joining, leaving, creating invitations, and revoking them. A mutation acting on behalf of a member checks active membership inside the transaction. Close the departing member's row and check remaining members while holding the space lock. The last departure succeeds and revokes outstanding invitations in that transaction. The space and membership history remain intact; having no active members is the orphaned state, not a separate deletion. Leaving while other members remain does not revoke invitations. If redemption wins a race with the final departure, the new member remains; if departure wins, the invitation is no longer redeemable. No orphan recovery or historical membership browsing is exposed in this version.

### Use a share code rather than an email binding or additional App Link

Generate at least 128 bits of randomness per code, reveal it only in the create response, and persist a digest for lookup. Use a seven-day lifetime initially and deny redemption after expiry or revocation. Any already eligible non-member who obtains the code can redeem it once. This supports recipients who have not opened Hibi without needing an account directory, email verification, or changes to the issuer. Present that trade-off in the share UI. Use Android's native share flow and manual entry with explicit confirmation. Submit invite codes only in authenticated HTTPS request bodies, not URLs, and exclude them from logs, telemetry, and persistent Android state.

### Keep new endpoints behind the existing Hibi client boundary

Add an account bootstrap operation and a space API for listing, creation, departure, and creating, listing, revoking, and redeeming invitations. Authorize these routes with existing Hibi access tokens; do not repurpose `hibi.time.read` as a space grant or change the issuer catalog. Preserve the existing time scope check and App Link. Use `401` for invalid authentication and a denial that does not disclose space existence to non-members. Surface invalid or unavailable invitations as non-authentication errors so Android does not renew the session for them. Return no raw tokens or invite codes in list responses and mark sensitive authenticated responses non-cacheable.

Reuse Android's protected request path for access tokens and the existing single-flight renewal. Only retry a rejected request once when a fresh credential is needed and the original `401` was issued before mutation; do not automatically replay writes after ambiguous network failures. The Cloud ingress needs only explicitly scoped routes and methods for the new API; the OAuth callback remains separate and unrouted by the backend.

### Share one Android active-space selection across the app

Keep one observable, in-memory selection owned by the authenticated app session, not by an individual screen or the server. It contains the selected space ID and is available to any screen or feature that needs a space, including after navigation or activity recreation within that session. Only a space in the caller's current memberships can be selected. Switching changes the context for subsequent space-scoped interactions; backend calls still pass a space ID explicitly, and the backend still checks active membership. An already submitted request targets the original space, but its late result must not be displayed as belonging to the newly selected space.

Represent no selection explicitly. Clear the selection when the user leaves the selected space, an authoritative membership refresh no longer includes it, or the app session ends or changes. Clear the previous session's space and invitation state and ignore late results. Do not persist the selection across process restarts or synchronize it across devices in this version.

## Risks / Trade-offs

- **A share code can be forwarded** → Only Hibi-eligible users can redeem it; use expiry, single use, revocation, and a clear sharing warning. Recipient-bound invitations can be introduced separately if needed.
- **A rolling release may overlap different API versions** → Keep initial and subsequent rollout migrations backward-compatible where possible, preserve the old API contract, and rehearse image rollback without automatic schema downgrade.
- **Startup migrations require runtime DDL access and make database health a readiness dependency** → Limit access to the Hibi database, keep credentials in existing secret-management machinery, restrict egress to the approved database path, and fail startup rather than serving mixed schema.
- **The first durable release introduces state to recover** → Document and rehearse backup and restore; treat the PostgreSQL lifecycle independently of the backend's image or GitOps rollback.

## Migration Plan

1. Verify against disposable PostgreSQL and the existing isolated issuer and Android harness. Exercise empty startup, repeated and concurrent startup, migration failure, data retention, concurrent account creation, invite and leave races, and old API compatibility.
2. Record the Auth Server revision in production and verify the canonical issuer, published signing keys, Hibi client redirect, admission rules, access-token audience and scope, and refresh rotation. If the existing release satisfies the contract, record that no issuer deploy is needed. If a reviewed Hibi dependency requires one, publish and roll out that revision through the existing Auth Server release process and verify the shared contract before proceeding. Do not include unrelated worktree edits.
3. Publish the tested Hibi backend image and record its immutable digest and source revision. Provision the dedicated Hibi PostgreSQL instance on `calcifer-cloud` using a separate Flux inventory. Configure the scoped database role, verified TLS, and off-node backups at the approved destination. Verify a restore to a separate database before routing production traffic to the new backend.
4. Pin the verified backend digest, reconcile the existing Cloud Hibi Flux inventory, and check database migrations, workload readiness, the protected time and spaces routes, and continued App Link behavior. Verify the old Android client can still read the time. Do not deploy Hibi resources to `calcifer-home`.
5. Build and sign a higher-version APK with the existing application ID and certificate. Verify the signature and update only the owner-authorized device in place, without uninstalling or clearing data. The owner approved doing the install before backend activation on the connected Samsung; spaces are unavailable until activation and the install is not production acceptance. After backend activation, complete owner-operated production acceptance: sign in, renew the session, read the time, create a space, and accept an invite with a second eligible account. Record outcomes without account identifiers, credentials, or codes.
6. If reverting this release, restore the prior backend image and route set without removing the database or backups. If a phone rollback is needed, use an owner-approved higher-version build of the prior client signed with the same key. Roll back Auth Server only if this change actually promoted it and its existing rollback procedure calls for it. Never revert or drop database schema or data automatically.
