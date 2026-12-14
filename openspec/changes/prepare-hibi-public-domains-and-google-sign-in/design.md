# Design

## Context

The Home and Cloud Homepage overlays use the same apex hostname with a Home router DNS override. Its shared authorization client has an exact apex callback. Hibi currently uses `hibi.calcifer.tech` for both APIs and the Calcifer browser callback; the release APK embeds both origins. The API accepts Calcifer-scoped tokens and already separates internal account IDs from external issuer/subject bindings. Shopping permissions and history refer to those internal IDs, not profile emails.

## Goals / Non-Goals

- Separate public content, a private dashboard and the canonical Cloud API without moving Hibi's database or changing the Shopping catalog bytes.
- Use one external identity provider directly on Android while keeping a small Hibi-only session boundary, not a replacement shared OAuth server.
- Preserve approved Hibi accounts, the release signer, widget functionality and catalog compatibility. Adopt the final Android application ID `io.calcifer.hibi`; keep fixtures and design previews separate.
- Do not publish to Play, enroll in Play App Signing, add open signup, change other Calcifer clients, or implement account deletion in this change. Record the remaining review requirements and avoid claiming Play approval or compliance based on a hostname change.

## Decisions

### 1. Explicit hostname ownership

Cloud serves the two public HTTPS sites from independently built images: `app/homepage/` and `app/hibi/website/`. Publish each image to GHCR and pin its tested digest in its Cloud deployment. Keep public content separate from Homepage's private service catalog and from the Hibi API deployment. Use exact host/path routing: `dashboard.calcifer.tech` to Homepage on both clusters, `api.hibi.calcifer.tech` to the Hibi backend only on Cloud, and `hibi.calcifer.tech` to public content plus the approved Digital Asset Links document. New API TLS must cover the nested hostname explicitly; a certificate only for `*.calcifer.tech` does not cover it. No general catchall for retired API, callback, or probe paths. Keep Store text and privacy/support links independent of a Play listing. Write the notice from a data inventory of real Google identity data, Hibi accounts/spaces/Shopping, shared membership, logs, backups, recipients and retention; disclose only actual behavior.

For Homepage update ingress, TLS, allowed hosts/external URL, exact issuer callback on both clusters, public DNS and the Home router override. Preserve split routing, current authentication and no-discovery behavior. Move the LAN override from apex to the new dashboard name after LAN and WAN testing. An apex redirect to a private dashboard would defeat the public site; there will be no redirect. Google Search Console DNS verification is optional and separate from serving the page.

### 2. Google authenticates; Hibi authorizes

Use Android Credential Manager Sign in with Google with the intended server client audience and a short-lived, one-time nonce issued by Hibi. Validate Google signature and rotating keys, issuer, audience, relevant validity and nonce on the backend before provisioning or issuing a session. Consume the challenge atomically. Use canonical issuer plus `sub`; do not use email, display name, or the availability of a Google account as access approval. Do not request Google service scopes or refresh tokens. Keep only public client identifiers in APK configuration. Google's supported signing configuration must match the new Android application ID and existing owner certificate; configure separate fixture inputs, never production trust in integration. Confirm dependency approval before introducing Credential Manager or verification dependencies. Use reviewed JWT verification and Google key discovery/cache; keep outbound HTTPS limited to approved Google key endpoints through the cluster's approved egress design, and fail closed if no usable key is available. Do not accept caller-provided key or discovery URLs.

Use short-lived opaque Hibi access credentials and one-use rotating opaque refresh credentials scoped to Hibi. Store only a one-way representation of credentials server-side, with expiration, revocation and account/admission checks. The new APK starts in its own storage and never reads or copies the legacy app's Calcifer refresh credentials. Preserve Keystore storage, single-flight renewal, known-pre-send versus uncertain rotation handling, and sign-out semantics. Expose credentials only at the Hibi session boundary, not through the public website. Keep the existing protected time response and explicit time-read grant; do not accept former Calcifer or Google provider credentials at resource endpoints. Compared with presenting a Google token on every API call, this keeps provider assertions out of resource requests and preserves Hibi-controlled session lifetime and revocation without running a general identity server.

### 3. Link existing accounts rather than import by email

Use the existing verified issuer/subject binding model. While the old sign-in is still usable, an approved, bounded linking flow proves control of the existing authenticated Hibi account and of the new Google subject independently. Link atomically, reject a conflicting binding and record only non-sensitive outcome evidence. Preserve the existing Hibi IDs and all dependent state. An identical email is not proof, even if Google verifies it. Hibi stays private: retain approved existing users through migration and require explicit account-level admission for any new Google subject; neither Google sign-in nor Calcifer administrator status confers access. Keep the linking operation unavailable after cutover, remove Hibi-specific legacy client trust, and do not remove shared issuer users or grants used by other clients. Support deliberate Google sign-in in the new app rather than retaining two modes. Keep the old installation usable for its independent Calcifer proof during the migration window.

### 4. Adopt the distribution application ID before Play setup

The final release ID is `io.calcifer.hibi`. The integration and design IDs are `io.calcifer.hibi.fixture` and `io.calcifer.hibi.design`. Keep the internal Kotlin namespace unchanged; it is not the Android or OAuth application ID. The owner signer stays the same, but Android installs the new app alongside `io.calcifer.hibi.demo.phone`. Do not uninstall the old app, copy its private storage or move its widget during the proof. After account continuity is verified, the owner can add the new widget and reapply local preferences. Stage a separate Digital Asset Links association for the new package using the owner certificate during approved acceptance; preserve the legacy association until its callback is retired. Do not publish a new association or APK while the release still registers the legacy callback.

### 5. Test transport and real Google separately

Keep the Gradle emulator path isolated. Inject Google-shaped synthetic assertions through test-only credential UI adaptation; the real Hibi API verifies them using disposable trust and real session/database behavior. Keep the legacy issuer test path only where needed for the bounded migration rehearsal. Use the approved signed owner APK for the real Google smoke; no personal-account UI automation. Check fresh sign-in, restoration, the same persisted account, and Shopping from the new API origin. Catalog caches are origin-scoped; verify usable offline seed and a complete refresh after the host change, without trusting arbitrary bytes copied from an old origin. Confirm any approved public Google consent-screen and privacy URLs before starting external testing.

## Risks / Trade-offs

- Wrong DNS/TLS order or callback → stage both DNS contexts and exact callback; verify sign-in from LAN and outside before retiring old names.
- Unexpected new account or mis-linked data → require both proofs, enforce uniqueness, rehearse with disposable accounts and confirm in-scope account continuity before retirement.
- The new application ID does not inherit local data, sign-in or widgets → install alongside the old APK, verify both identity proofs, sign in on the new APK and confirm the same server data. Re-add the widget only after continuity is verified. Keep overlapping routes temporary.
- Google outage or key rotation → existing valid Hibi sessions are independent of Google until new authentication is required; expired or unavailable trusted keys fail closed for new assertions. Rehearse rotation and refusal cases.
- Public host inadvertently reveals internal paths or auth session details → explicit route isolation, read-only site, no private dashboard links, no request tokens or personal diagnostics in logs or public pages.

## Migration Plan

1. Validate render of both clusters and controlled Cloud staging; stage dashboard DNS/TLS/callback, move Homepage and verify both networks, then assign the apex to the public site and remove its LAN override. Verify the Hibi site's public content and association independently.
2. Prepare the Google registration, target API routes/TLS, bounded migration flow and the newly identified signed APK. Dry-run account linking, database backup/restore, new sessions, migration rollback and both emulator suites. Verify the complete catalog on the new origin without publishing a different catalog revision.
3. Before any live linking or cutover, obtain explicit authorization; link and verify the in-scope accounts. Confirm old account IDs, membership and Shopping continuity with approved data-safe checks. Install the newly identified APK alongside the legacy app after owner approval. Validate the real Google flow on the owner device and both new HTTPS hosts. Any coexistence is limited to the agreed migration window.
4. Retire old `hibi.calcifer.tech/api/v1` routing, the browser callback and legacy App Links association, the linking path and Calcifer's Hibi client and token trust; verify no redirect, mixed issuer acceptance, or regression to Homepage. Bind the final APK and Cloud digest to accepted evidence. Do not submit to Play.
5. If pre-cutover checks fail, stop before withdrawal. For an approved rollback, preserve PostgreSQL and completed links, restore only the last compatible route/image/issuer configuration within the maintenance plan, and keep the legacy app installed while resolving unverified continuity. Do not revert migrations or leave legacy trust enabled as a fallback after completion.

Official references: [Android Credential Manager Sign in with Google](https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation), [Google server-side ID token verification](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token), and [Google Play user data requirements](https://support.google.com/googleplay/android-developer/answer/10144311).
