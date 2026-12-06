# Tasks

## 1. Declarative Identity and Credentials

- [ ] 1.1 Extend the user catalog for Google-only, local-only, and dual-method accounts. Verify configuration tests accept a local user with no email, preserve configured groups and subjects, and reject unknown groups, duplicate subjects, and ambiguous case-insensitive usernames or Google identifiers.
- [ ] 1.2 Resolve and validate the per-user Secret-backed hash references, and keep the legacy single-account mode compatible. Verify configuration tests cover valid independent bindings, missing or unsupported hashes, mixed modes, the global disable switch, and the existing administrator configuration.

## 2. Browser Login and Claims

- [ ] 2.1 Resolve local browser login to the selected user's own credential while retaining CSRF, bounded password work, and authentication-method provenance. Verify focused tests cover success, cross-account password rejection, generic invalid-credential responses, and no credential material in diagnostics.
- [ ] 2.2 Make email claims conditional in issued access tokens, ID tokens, and UserInfo. Verify a local-only user with no email has neither email claim even with the `email` scope, and verify the existing Google-linked administrator's subject, groups, and established claims through both login methods.

## 3. Isolated Acceptance Tests

- [ ] 3.1 Extend the browser contract with at least two disposable, locally generated credentials and different group memberships, without Google egress or personal credentials. Verify each user can complete the browser authorization flow for a permitted client, and a correct password cannot authorize a client whose group or required Google authentication policy is not satisfied.
- [ ] 3.2 Run focused Rust identity, browser, and state contract checks for equivalent Cloud/Home identity, Home isolation without Google, mixed-configuration rejection, and existing Google and administrator compatibility. Record the isolated results without provisioning live test users.

## 4. Operations and Rollback

- [ ] 4.1 Document declarative user and group membership, per-user SOPS-backed hash references, safe credential rotation and disablement, and the repeatable local test setup. Verify the runbook includes a configuration example with placeholders only and distinguishes disabling future login from revoking already issued tokens.
- [ ] 4.2 Rehearse the paired Cloud/Home configuration transition and rollback with disposable data. Verify both profiles preserve the existing administrator and that reversing the candidate restores a compatible image and configuration. Document the required post-cutover approval for live deployment; do not change either live cluster as part of this task.
