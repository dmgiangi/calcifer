# Design

## Context

The existing Hibi flow uses browser Authorization Code + `S256` PKCE, an in-memory access token, and a Cloud-only API that validates JWTs locally. The Rust issuer has a generation-fenced Redis store shared by Cloud and Home, but neither its token endpoint nor the shared native client registration supports refresh. The archived E2E change already provides an isolated emulator harness and an owner-signed APK delivery path.

## Goals / Non-Goals

**Goals:** Restore a legitimate Android session after process loss or ordinary access expiry; make one-time redemption and reuse revocation reliable across issuer pods; verify and release both sides without changing the protected resource's contract.

**Non-goals:** A renewal for every resource request, an always-running background worker, a new API-side session database, global OIDC logout, new account grants, or a different Android distribution channel.

## Decisions

### Enable refresh explicitly, without changing existing grants by default

Keep Authorization Code + `S256` PKCE, exact redirects, public client auth `none`, and normal ID token verification at interactive sign-in. Require a refresh-enabled registration and an explicitly requested and approved offline grant (`offline_access`) at authorization; document and test the issuer's OIDC offline-consent policy. Old Hibi builds do not request offline access and still get the code-only response. Only `hibi-android` opts in initially. Do not add offline access to Hibi API permissions. Refresh uses the configured issuer's existing token endpoint; it does not accept the access token as a refresh credential or require an old ID token. Keep the current Hibi JWT audience, signed client binding, scope, subject and type. Re-evaluate trusted identity, authentication provenance and current policy before each issuance, and never expand the original resource grants. The ID token authenticates the interactive login; its original expiry does not end a refresh session.

### Track one refresh session per authorization and commit rotations atomically

Use opaque, high-entropy tokens with lookup/verification by digest; do not retain raw tokens in Redis. A session records the client and trusted principal/provenance, granted scopes, current token, state route and bounded expiry. Keep consumed-token verifiers associated with that session for as long as it can renew. A verified replay revokes the current session even if several later rotations have succeeded. An unknown credential or a request for another client must not revoke an unrelated session. Keep configurable idle and absolute expiry; rotating cannot extend the absolute end. The candidate defaults are 7 days idle and 30 days absolute; confirm these and Redis retention before production promotion.

Reuse the issuer's generation-bound state route and extend its atomic mutation for refresh state: advancing the active token and recording consumption must commit together; revoking on verified reuse must be serialized with rotation. Return tokens only after the state commit is confirmed. Use shared Redis for connected production state across both clusters. Do not seed Home-local state with a connected refresh session or retry a timed-out write on another route. In production, do not issue or redeem offline grants while connected refresh state is unavailable; code-only flows keep their existing isolation behavior. An old generation cannot renew. This avoids putting long-lived credentials into a process-local fallback or introducing a separate store.

### Store the refresh credential once and share renewal across callers

Encrypt a private, backup-excluded Android record with an authenticated cipher and a non-exportable Keystore key. Bind the record to the app environment (issuer, client, and API configuration). Persist no plaintext token or persistent access/ID token. Reuse the process-wide session owner, with a single in-flight renewal per session generation and a way for all callers to await its outcome. Recheck the current access token before starting renewal, and compare a delayed API `401` against the token actually used. Retry an eligible protected request at most once when fresh access is available; do not refresh on `403`. Use `expires_in` with a monotonic clock for the access-token lifetime. Restore in the foreground on demand after process death, without scheduling background work. Publish the replacement access token only after the next refresh credential is durably stored. Local sign-out invalidates the Android session generation and clears the store; a late result must not write or republish that session.

### Fail safely when delivery or storage is ambiguous

Record a renewal as in-flight before submitting the one-time credential, and replace that record atomically with the next credential on success. After a lost response, failed persist, or process death with an unresolved attempt, do not implicitly reuse the old token. A clearly pre-send/offline failure can leave the unused credential available. If consumption cannot be ruled out, require fresh interactive sign-in rather than add a replay grace window or return a successor to a bearer replay. A definitive issuer rejection or unusable local key also ends restoration. Disable automatic resubmission of the refresh POST in the app or any in-scope forwarding path.

## Risks / Trade-offs

- A rotation may commit even though Android never gets or saves the response. Strict reuse protection intentionally trades silent recovery in this case for a new sign-in.
- Verified old-token reuse may revoke a legitimate session; sharing one Android renewal and avoiding automatic resubmission prevents expected app traffic from causing it.
- Sessions and consumed-token markers use Redis space for longer than authorization codes. Bound their lifetimes, check expected state size and expiry, and monitor the existing no-eviction behavior. Report outcomes and counts only, never token values or secret-bearing request data.
- Revocation stops renewal, not API use of an already-issued access JWT. Keep the existing short access-token policy; do not add introspection to Hibi API in this change.

## Migration Plan

1. Run the issuer regression/state tests and existing Hibi integration harness extended for Android 16 and 17, using disposable real issuer, Redis, API, browser and accounts. Confirm the old client still works and rehearse old-issuer/new-app behavior before publication. No live endpoints in automated tests.
2. With operator approval, publish the tested issuer artifact and promote its same digest to both Cloud and Home overlays in one GitOps commit, initially with the existing code-only catalog. Wait for both Flux reconciliations and healthy Redis, OIDC and existing-client checks. Only then enable Hibi refresh in the shared catalog and verify both issuer roles are ready before updating the APK. No Hibi backend, route, or App Link rollout.
3. Build, lint, sign and verify an update APK with the existing production package, signing identity, endpoints, verified App Link, and an increased version code. With operator approval, deliver it to the authorized device using the existing owner-operated channel. An existing installation signs in once to obtain a refresh credential. The owner verifies protected access and silent restoration after killing the process; record outcomes only.
4. Rehearse rollback before promotion: disable the Hibi refresh opt-in (retaining code + PKCE) before or with restoring the prior compatible image/catalog in both overlays. The newer APK must offer code-only sign-in if the issuer no longer supports Hibi refresh. If the app must roll back, use an approved compatible signed build of the previous behavior that Android can install as an update. Rollback must not require a shared Redis reset, changing the signing identity, or changing unrelated applications. Refresh sessions unavailable after rollback can require one fresh login.
