# Design

## Context

The Home and Cloud Homepage overlays use the same apex hostname with a Home router DNS override. Its shared authorization client has an exact apex callback. Hibi currently uses `hibi.calcifer.tech` for both APIs and the Calcifer browser callback; the release APK embeds both origins. The API accepts Calcifer-scoped tokens and already separates internal account IDs from external issuer/subject bindings. Shopping permissions and history refer to those internal IDs, not profile emails.

## Goals / Non-Goals

- Separate public content, a private dashboard and the canonical Cloud API without moving Hibi's database or changing the Shopping catalog bytes.
- Use one external identity provider directly on Android while keeping a small Hibi-only session boundary, not a replacement shared OAuth server.
- Leave legacy account rows intact and start the owner on a fresh Google-only account. Preserve the release signer, widget functionality and catalog compatibility. Adopt the final Android application ID `tech.calcifer.hibi`; keep fixtures and design previews separate.
- Do not publish to Play, enroll in Play App Signing, change other Calcifer clients, or implement account deletion in this change. Record the remaining review requirements and avoid claiming Play approval or compliance based on a hostname change.

## Decisions

### 1. Explicit hostname ownership

Cloud serves the two public HTTPS sites from independently built images: `app/homepage/` and `app/hibi/website/`. Publish each image to GHCR and pin its tested digest in its Cloud deployment. Keep public content separate from Homepage's private service catalog and from the Hibi API deployment. Use exact host/path routing: `dashboard.calcifer.tech` to Homepage on both clusters, `api.hibi.calcifer.tech` to the Hibi backend only on Cloud, and `hibi.calcifer.tech` to public content only after the legacy Android association is retired. New API TLS must cover the nested hostname explicitly; a certificate only for `*.calcifer.tech` does not cover it. No general catchall for retired API, callback, or probe paths. Keep Store text and privacy/support links independent of a Play listing. Write the notice from a data inventory of real Google identity data, Hibi accounts/spaces/Shopping, shared membership, logs, backups, recipients and retention; disclose only actual behavior.

For Homepage update ingress, TLS, allowed hosts/external URL, exact issuer callback on both clusters, public DNS and the Home router override. Preserve split routing, current authentication and no-discovery behavior. Move the LAN override from apex to the new dashboard name after LAN and WAN testing. An apex redirect to a private dashboard would defeat the public site; there will be no redirect. Google Search Console DNS verification is optional and separate from serving the page.

### 2. Google authenticates; Hibi authorizes

Use Android Credential Manager Sign in with Google with the intended server client audience and a short-lived, one-time nonce issued by Hibi. Validate Google signature and rotating keys, issuer, audience, relevant validity and nonce on the backend before provisioning or issuing a session. Consume the challenge atomically. Use canonical issuer plus `sub`; do not use email, display name, or the availability of a Google account as access approval. Do not request Google service scopes or refresh tokens. Keep only public client identifiers in APK configuration. Google's supported signing configuration must match the new Android application ID and existing owner certificate; configure separate fixture inputs, never production trust in integration. Confirm dependency approval before introducing Credential Manager or verification dependencies. Use reviewed JWT verification and Google key discovery/cache; keep outbound HTTPS limited to approved Google key endpoints through the cluster's approved egress design, and fail closed if no usable key is available. Do not accept caller-provided key or discovery URLs.

Use short-lived opaque Hibi access credentials and one-use rotating opaque refresh credentials scoped to Hibi. Store only a one-way representation of credentials server-side, with expiration, revocation and account/admission checks. The new APK starts in its own storage and never reads or copies the legacy app's Calcifer refresh credentials. Preserve Keystore storage, single-flight renewal, known-pre-send versus uncertain rotation handling, and sign-out semantics. Expose credentials only at the Hibi session boundary, not through the public website. Keep the existing protected time response and explicit time-read grant; do not accept former Calcifer or Google provider credentials at resource endpoints. Compared with presenting a Google token on every API call, this keeps provider assertions out of resource requests and preserves Hibi-controlled session lifetime and revocation without running a general identity server.

### 3. Register fresh Google accounts without Calcifer

After explicit rollout approval, set `HIBI_GOOGLE_SIGNUP=open` on the canonical Google backend. Normal Google sign-in on the existing APK can then enroll an unbound verified subject without a code. Verify the assertion and consume its one-time challenge before inserting admission, creating an account and binding, and issuing a session in the same transaction. The account starts with no memberships, carts or `hibi.time.read`; equal email claims and legacy identities never transfer access. An existing binding without admission remains denied. Keep rate limits and private resource guards; do not expose signing or provisioning outside the Google session boundary. The default `private` mode retains `.9` behavior as a fallback. Turning off open signup does not remove established accounts. Leave legacy rows and unrelated issuer clients intact.

### 4. Adopt the distribution application ID before Play setup

The final release ID is `tech.calcifer.hibi`. The integration and design IDs are `io.calcifer.hibi.fixture` and `io.calcifer.hibi.design`. Keep the internal Kotlin namespace unchanged; it is not the Android or OAuth application ID. The owner signer stays the same, but Android treats the release as a separate app from the legacy `io.calcifer.hibi.demo.phone` and the pilot `io.calcifer.hibi`. Do not uninstall the old app, copy its private storage or move its widget during the proof. After the fresh Google session is verified, the owner can add the new widget and reapply local preferences. Preserve the legacy association only until its callback is retired. The new APK does not use App Links for Google sign-in. Adding a new verified link and Digital Asset Links association is deferred to a separate change if needed.

### 5. Test transport and real Google separately

Keep the Gradle emulator path isolated. Inject Google-shaped synthetic assertions through test-only credential UI adaptation; the real Hibi API verifies them using disposable trust and real session/database behavior. Use the approved signed owner APK for the real Google smoke; no personal-account UI automation. Check first registration, denied invalid or withdrawn identities, restoration of the same new account, and Shopping from the new API origin. Catalog caches are origin-scoped; verify usable offline seed and a complete refresh after the host change, without trusting arbitrary bytes copied from an old origin. Confirm any approved public Google consent-screen and privacy URLs before starting external testing.

## Risks / Trade-offs

- Wrong DNS/TLS order or callback → stage both DNS contexts and exact callback; verify sign-in from LAN and outside before retiring old names.
- Resource abuse or cross-account access → keep public registration opt-in and rate-limited, verify assertions and challenges, and test concurrency and membership isolation with disposable data.
- The new application ID does not inherit local data, sign-in or widgets → install alongside the old APK, verify the Google-only session and confirm the new account cannot access old data. Keep overlapping routes temporary.
- Google outage or key rotation → existing valid Hibi sessions are independent of Google until new authentication is required; expired or unavailable trusted keys fail closed for new assertions. Rehearse rotation and refusal cases.
- Public host inadvertently reveals internal paths or auth session details → explicit route isolation, read-only site, no private dashboard links, no request tokens or personal diagnostics in logs or public pages.

## Migration Plan

1. Validate render of both clusters and controlled Cloud staging; stage dashboard DNS/TLS/callback, move Homepage and verify both networks, then assign the apex to the public site and remove its LAN override. Verify the Hibi site's public content independently.
2. Prepare open signup and rehearse both signup policies, session restoration and account isolation with disposable PostgreSQL and synthetic identities. Verify that existing Samsung APK sign-in needs no code or app update and that catalogs remain unchanged.
3. Obtain separate production approval. Enable signup only on the canonical Google backend and update the privacy notice in step with the behavior. Verify fresh Google sign-in, session restoration, protected Shopping and the catalog on the owner device before retiring legacy support.
4. Retire old `hibi.calcifer.tech/api/v1` routing, the browser callback and legacy App Links association, the linking path and Calcifer's Hibi client and token trust; verify no redirect, mixed issuer acceptance, or regression to Homepage. Bind the final APK and Cloud digest to accepted evidence. Do not submit to Play.
5. If pre-cutover checks fail, stop before withdrawal. For an approved rollback, preserve PostgreSQL and the owner admission, and restore only the last schema-compatible route/image/issuer configuration. Do not revert migrations or leave legacy trust enabled as a fallback after completion.

Official references: [Android Credential Manager Sign in with Google](https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation), [Google server-side ID token verification](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token), and [Google Play user data requirements](https://support.google.com/googleplay/android-developer/answer/10144311).
