# Tasks

## 1. Rust Authorization Server

- [x] 1.1 Add native-client opt-in, offline-access approval and discovery, and code-to-refresh issuance while preserving `S256` PKCE, exact callbacks and old responses. Test valid and invalid registrations, consent/opt-in, old Hibi code-only login, and unchanged confidential and machine clients.
- [x] 1.2 Implement bounded opaque refresh sessions, verifier storage, atomic rotation and session-scoped reuse revocation. Test initial exchange, multiple rotations, simultaneous redeemers, replay after multiple rotations, unrelated-session survival, expiry, wrong-client rejection, current membership rechecks, and unchanged Hibi JWT claims.
- [x] 1.3 Verify the refresh state route with disposable Redis and the issuer's Cloud/Home profiles: same-generation restart and cross-instance redemption, revocation visibility, ambiguous writes, no local fallback, and rejection across generation changes. Run the focused Rust and GitOps contract checks and record non-sensitive results.

## 2. Hibi Android

- [x] 2.1 Request offline access for the enabled Hibi registration, parse initial and rotated credentials, and persist refresh state in an authenticated encrypted, backup-excluded record backed by Android Keystore. Verify only the refresh credential is persisted, environment mismatches and unavailable keys fail safely, and the code-only fallback can still sign in.
- [x] 2.2 Implement foreground session restoration and a shared in-flight refresh for all protected callers. Verify that concurrent callers trigger one exchange, the replacement credential is saved before access is released, a stale `401` does not cause another refresh, and `403` does not refresh at all.
- [x] 2.3 Define user-visible states for expiry, denial, unavailable network, and unknown rotation outcome. Test process death before and after durable replacement, no repeat of a possibly consumed refresh token, and sign-out rejecting a late refresh result. Verify widget behavior stays unchanged.

## 3. Automated Integration and Release Gate

- [x] 3.1 Extend the existing command-line harness to start disposable Rust issuer, Redis and Hibi API, with test-only TLS/redirect settings, deterministic expiry and renewal barriers, and sanitized per-operation counts. Verify repeatable isolated setup and teardown without production endpoints, accounts, keys or state.
- [x] 3.2 Run the real browser-to-API suite on **Android 16 (API 36)** and **Android 17 (API 37)**: allowed and denied sign-in, `force-stop` and relaunch without another browser flow, overlapping protected calls after access expiry with exactly one issuer renewal, successful use of the replacement credential on a further renewal, and recovery to sign-in after an issuer rejection. Verify actual API timestamps and record a pass/fail for each OS without retaining credentials or tokens.
- [x] 3.3 Rehearse upgrade and rollback offline: candidate issuer with the code-only catalog; old APK with the enabled issuer; updated APK with the prior issuer; previous app behavior in an installable signed-update rehearsal build. Verify both Flux overlays render with supported image/catalog combinations, the protected API contract is unchanged, and the known loss-of-session case requires only a fresh login. Record Rust and both-emulator gate results before requesting production promotion.

## 4. Approved Production Rollout and Acceptance

- [x] 4.1 Confirm refresh idle/absolute lifetimes, expected Redis state retention, and the rollback revision with the operator. After approval, publish the exact verified issuer artifact with the existing release workflows. Promote the same digest to Cloud and Home in one GitOps commit with the code-only catalog; record both Flux reconciliations and issuer health, Redis connectivity, and OIDC regression checks.
- [x] 4.2 With production configuration approval, enable refresh only for `hibi-android` in the shared catalog. Verify both issuer roles reconcile the intended registration on the approved digest, without any grant changes, API rollout, or App Link changes.
- [x] 4.3 Build, lint and sign the production APK update using the existing owner signing procedure outside the repository. Verify the package, signature, increasing version code, HTTPS endpoints, and verified App Link. After separate APK rollout approval, deliver the update to the authorized Android 16 device through the existing channel.
- [ ] 4.4 Have the owner complete the manual production smoke: sign in once, obtain a protected timestamp, terminate the app process, reopen without browser sign-in, and obtain another protected timestamp. Record outcome only, and include the exact issuer and APK revisions and approved rollback procedure without identities, credentials, tokens or screenshots.
