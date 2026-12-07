# Tasks

## 1. Declarative Identity and Credentials

- [x] 1.1 Extend the user catalog for Google-only, local-only, and dual-method accounts. Verify configuration tests accept a local user with no email, preserve configured groups and subjects, and reject unknown groups, duplicate subjects, and ambiguous case-insensitive usernames or Google identifiers.
- [x] 1.2 Resolve and validate the per-user Secret-backed hash references, and keep the legacy single-account mode compatible. Verify configuration tests cover valid independent bindings, missing or unsupported hashes, mixed modes, the global disable switch, and the existing administrator configuration.

## 2. Browser Login and Claims

- [x] 2.1 Resolve local browser login to the selected user's own credential while retaining CSRF, bounded password work, and authentication-method provenance. Verify focused tests cover success, cross-account password rejection, generic invalid-credential responses, and no credential material in diagnostics.
- [x] 2.2 Make email claims conditional in issued access tokens, ID tokens, and UserInfo. Verify a local-only user with no email has neither email claim even with the `email` scope, and verify the existing Google-linked administrator's subject, groups, and established claims through both login methods.

## 3. Isolated Acceptance Tests

- [x] 3.1 Extend the browser contract with at least two disposable, locally generated credentials and different group memberships, without Google egress or personal credentials. Verify each user can complete the browser authorization flow for a permitted client, and a correct password cannot authorize a client whose group or required Google authentication policy is not satisfied.
- [x] 3.2 Run focused Rust identity, browser, and state contract checks for equivalent Cloud/Home identity, Home isolation without Google, mixed-configuration rejection, and existing Google and administrator compatibility. Record the isolated results without provisioning live test users.

## 4. Operations and Rollback

- [x] 4.1 Document declarative user and group membership, per-user SOPS-backed hash references, safe credential rotation and disablement, and the repeatable local test setup. Verify the runbook includes a configuration example with placeholders only and distinguishes disabling future login from revoking already issued tokens.
- [x] 4.2 Rehearse the paired Cloud/Home configuration transition and rollback with disposable data. Verify both profiles preserve the existing administrator and that reversing the candidate restores a compatible image and configuration. Document the required post-cutover approval for live deployment; do not change either live cluster as part of this task.

## Local verification evidence

- Loopback-only Rust suite (`cargo test --locked --offline`): 26 passed, 4 opt-in tests ignored. The HTTP browser contract exercised two generated local credentials and distinct groups through CSRF, code, PKCE, token and UserInfo. Invalid and cross-account passwords had the same response; correct passwords did not bypass client group or method policy. The dual-method administrator retained its claims through both methods; the loopback Google fixture rejected unknown and unverified identities. Catalog validation rejected duplicate YAML user keys as well as conflicting bindings.
- Disposable Redis contract: 1 passed. Cloud completed administrator authorization before Home started. Isolated Home completed password login and returned the same administrator claims without Google or connected state. Connected Cloud and Home returned the same member identity, and isolated Home returned the same member claims. Diagnostic checks passed without exposing credentials, hashes, codes, or tokens.
- Paired offline GitOps rehearsal: 1 passed with `AUTH_LOCAL_ROLLBACK_IMAGE` set to the exact `linux/amd64` image pinned in both overlays (`sha256:e7be036625a10f26626a3f94f0e03121c009f9d2d10a5a703e3386ae768684e8`). The working build verified the fixture administrator against the rendered legacy, image-only, per-user, and restored inputs. The complete renders were restored, and the pinned image's no-network `--check-config` run accepted both restored legacy profiles and rejected both per-user profiles. No real Secrets, live clusters, or production logins were used. Live rollout still requires separate operator approval after the Rust cutover.
- Hibi issuer prerequisite: passed. The isolated issuer authenticated two local identities and enforced group membership. The Android prototype build, native public client, browser integration on Android, and Hibi end-to-end checks are separate.
