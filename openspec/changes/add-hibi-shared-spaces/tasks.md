# Tasks

## 1. Persistence and Hibi Account Identity

- [x] 1.1 Obtain approval for new dependencies and add PostgreSQL support via SQLx, embedded versioned migrations, and startup readiness gating. Verify a freshly provisioned disposable database, a second start, concurrent starts, an upgrade preserving rows, and refusal to serve on a failed migration or broken connection.
- [x] 1.2 Extract the `LoginIdentityProvider` trait and the single Calcifer OIDC implementation around current token validation. Verify acceptance of valid Hibi access tokens, rejection of invalid or foreign credentials, and unchanged time route, scope, and App Link behavior.
- [x] 1.3 Implement the transactional account bootstrap and lookup using `(issuer, subject)`. Verify overlapping first requests converge without orphan accounts, renewed tokens retain identity, distinct subjects stay separate, and rejected credentials leave no identity rows.

## 2. Spaces and Invitations API

- [x] 2.1 Implement space creation, listing, active-member access, and voluntary leave with membership history. Verify atomic first membership, isolation from non-members, immediate authorization loss on leave, and that concurrent departures can retain an orphaned space with every account reference and join and leave time intact.
- [x] 2.2 Enforce the name check on creation using the caller's active memberships. Verify independent IDs for matching names, conflicts with matching active memberships (including joined spaces, case and surrounding whitespace, and concurrent creates), and name reuse after leaving.
- [x] 2.3 Implement invitation issuance, pending listing, revocation, and transactional redemption. Verify expiry, concurrent and repeated attempts, revocation on the final departure and its race with redemption, acceptance of an invitation to a distinct same-name space, and preservation of each period across repeated joins and leaves. Verify that an active member does not consume a code and that codes appear only in issuance responses and are not stored or logged in plaintext.
- [x] 2.4 Exercise the full API flow for two eligible accounts and one unrelated account using disposable PostgreSQL. Verify both members have identical invite and space permissions, the creator can leave without transferring ownership, and no global role or guessed space ID bypasses membership.

## 3. Android

- [x] 3.1 Extend the existing protected request lifecycle to support the account and spaces API. Verify renewal still coalesces, non-auth denials do not trigger refresh, ambiguous writes are not replayed, and sign-out prevents late data from a prior account from appearing.
- [x] 3.2 Add the spaces UI for listing, creation, sharing and revoking invite codes, explicit invite acceptance, and leaving. Cover the successful flow, an unavailable code, and a successful last-member departure in focused tests; verify the invite code is not retained across session changes or persisted by Hibi.
- [x] 3.3 Add the app-wide active-space selection scoped to the authenticated session. Verify two screens read the same selection, same-name spaces can be distinguished and switched by ID, late results cannot be shown under the wrong space, and leaving, membership refresh, sign-out, and account changes clear an invalid selection.
- [x] 3.4 Extend and run the isolated integration harness on Android 16 and 17 with disposable PostgreSQL, the real issuer, and separate fixture users. Verify that the second eligible user can accept after first sign-in, both see the same space, switching changes the app-wide selection, the last member can leave, an ineligible user cannot join, and existing sign-in, renewal, time, and widget behavior remains covered.

## 4. Cloud Deployment Preparation

- [x] 4.1 Document the PostgreSQL contract and rehearse database backup and restore with disposable state. Record the approved database target, scoped role needs, and secret delivery approach before any production provisioning; verify restored records can be read by the backend.
- [x] 4.2 Prepare the Hibi Cloud-only manifests and image packaging for database connectivity and the exact new routes. Render the Cloud and Home overlays; verify scoped ingress/egress, secret references without secret material, migration-aware readiness, unchanged OAuth callback handling, and no new Home or issuer resources.
- [x] 4.3 Rehearse backend-first rollout and application rollback against retained database state. Record the tested local image, storage recovery, and owner-approved Android update procedure; verify the old client can still request the time and the previous backend image can be restored without deleting the database.

## 5. Production Rollout and Acceptance

- [x] 5.1 Verified Cloud and Home Auth Server were Ready at `b0c200a` and used the same image digest `sha256:0b5f0e5b6665eb868ba9564c0d3cec67a8eeaae26fad8cecd4963df48c5130c8`. Live discovery advertised the canonical issuer, JWKS and refresh grant; the deployed catalog retains the existing Hibi callback, admission, audience and scopes. The previous owner smoke exercised that login and renewal contract. No Auth Server deploy is needed for shared spaces; rerun interactive acceptance in 5.6.
- [x] 5.2 [Publication workflow](https://github.com/dmgiangi/calcifer/actions/runs/47871838798) passed locked tests and the PostgreSQL image smoke. Verified `linux/amd64` backend manifest `sha256:1768a3e39d3549a85611268628dae6321eff4b57df09451cff2af458a77edd7a` from source `ba4eb0ff98af98e4cbd8bd7555a1e40905951ad8`. Production rollback remains `sha256:87f60a639d7f16725b6a2ff8a737329ec1f912602134188a9027fd1ac90b55db`.
- [ ] 5.3 Provision Hibi PostgreSQL on `calcifer-cloud` in a separate Flux inventory. Verify persistent storage, scoped role, TLS and credential delivery, and encrypted off-node backups at the approved destination. Verify restoration to a separate database before activation.
- [ ] 5.4 Activate the new backend using the verified digest in the existing Cloud Hibi Flux inventory. Verify reconciliation, readiness after migrations, protected time and spaces routes, old-client time compatibility, unchanged App Links, and no Hibi resource changes on Home.
- [x] 5.5 Build, sign, and verify a higher-version owner APK. With the owner's approval to install before backend activation, updated the Samsung SM-A546B in place from `0.1.2` to `0.1.3` (code `3`) with the same application ID and signing certificate. The installed APK matches SHA-256 `80117e659e47f6bb8fccc182fbeec0d5044ae6df4d735073f60191f27365aca5`; the Hibi App Link is still verified. No uninstall, app-data clear, widget removal, or device security change. Production acceptance remains open.
- [ ] 5.6 Complete owner-operated production acceptance for login, session renewal, protected time, and shared space creation and invitation acceptance with two eligible accounts. Record sanitized outcomes and close the change only after the production checks pass.
