# Tasks

## 1. Domains and public sites

- [x] 1.1 Prepare the Cloud and Home Homepage overlay changes and exact OIDC redirect transition. Render both overlays and test TLS, dashboard redirects, host allowlists, and public versus LAN DNS on the operator-approved production hostname; keep the old certificate name and callback during the transition.
- [ ] 1.2 Build and deploy the two lightweight static public sites from independent container modules at `app/homepage/` and `app/hibi/website/`, including the Hibi support/privacy pages. Review the notice against actual data handling and verify anonymous HTTPS access, mobile layout, keyboard access, and that neither site exposes private services or an unavailable Play listing.
- [x] 1.3 Prepare the Cloud-only API origin and assetlinks split. Check separate DNS/TLS, existing API authorization, exact catalog/localization responses, and explicit rejection for retired callback/API paths and private probes in the rendered final route set.

## 2. Google and application sessions

- [ ] 2.1 Confirm Google Android and server client configuration for `io.calcifer.hibi` and the existing owner certificate in a dedicated non-Play registration; keep public IDs separate from fixture values. Review approved dependency choices and key endpoint egress before implementing them; verify the consent/login environment with approved execution only.
- [ ] 2.2 Implement the Hibi challenge and Google assertion verifier with isolated key fixtures. Test wrong signer, audience, issuer, expiry, challenge reuse and key rotation as well as approval/denial; verify that provider tokens never grant direct resource access.
- [ ] 2.3 Implement Hibi-owned access and revocable rotating refresh sessions, retaining time permission and Shopping membership checks. Verify expiry, session separation, replay, revocation, concurrent renewal, and the existing authenticated success and denial contracts with disposable PostgreSQL.
- [ ] 2.4 Implement and rehearse bounded linking of approved existing accounts using both independent proofs. Verify idempotent and conflicting links, no email-based matching, unchanged IDs/memberships/invitations/carts/archive/order, rejection of unapproved subjects and no automatic public signup; record a safe recovery path for unresolved links.

## 3. Android and isolated acceptance

- [x] 3.0 Set the final Android application IDs to `io.calcifer.hibi`, `io.calcifer.hibi.fixture`, and `io.calcifer.hibi.design`. Verify all APK manifests and update the signing and test package checks without changing the internal namespace or the production association.
- [ ] 3.1 Replace the release Calcifer browser login with Google Credential Manager, Hibi session renewal and the new API origin; do not import legacy refresh state and remove the callback from the new app and link the real privacy notice. Verify sign-in outcomes, secure restoration, unchanged widget and catalog behavior when offline or refreshing against the new origin.
- [ ] 3.2 Adapt the Gradle test harness to use synthetic assertions and the real Hibi API/session boundary with disposable PostgreSQL. Run Android 16 and 17 integration, API/contract checks, an issuer regression for Homepage, and migration/recovery rehearsals without contacting live Google or production identities.
- [ ] 3.3 Build and verify a signed owner APK for `io.calcifer.hibi` with the existing owner certificate. Validate the release manifest, side-by-side install expectations and public association data without uploading artifacts, disclosing signing material, or substituting test trust.

## 4. Operator-approved rollout and handoff

- [x] 4.1 After approval, stage and validate the new dashboard hostname and callback from LAN and WAN. Only then move the apex override and publish the sites; confirm the apex is public from both networks and the private dashboard still logs in through Calcifer.
- [ ] 4.2 After a verified isolated backup/restore and separate migration/device approval, perform the bounded production identity linkage and install the new owner APK alongside the legacy app. Confirm real Google login, the same existing account and Shopping data, normal TLS, the catalog, widget setup and session restoration on the owner phone, without recording private data.
- [ ] 4.3 After successful owner acceptance, retire old Hibi API routes, browser callback, legacy App Links association, linking path, Hibi Calcifer client and legacy trust. Verify old requests fail without redirect, the new API and catalog remain live, Homepage and other issuer clients still work, and rollback boundaries are recorded. Stop if verified account continuity is missing.
- [ ] 4.4 Document the remaining Play prerequisites separately: appropriate Data safety answers, review access, verified data/account deletion requirements and future Play App Signing/Test Track decisions. Verify no bundle, store listing, tester track or publication has been submitted by this change.
