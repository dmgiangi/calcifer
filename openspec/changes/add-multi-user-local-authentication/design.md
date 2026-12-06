# Design

## Context

See `proposal.md` for scope. In `authorization-server/src/config.rs`, the existing catalog already declares groups and user memberships, but `User` requires email and `LocalLogin` resolves one username and one hash. Browser login already records the canonical subject and authentication method; token and UserInfo generation currently assume that every human user has an email. The Rust cutover is a separate change with a Java rollback baseline.

## Goals / Non-Goals

**Goals:** One catalog for identity and authorization, independent credential bindings for local users, deterministic isolated tests without Google access, and a reversible transition for both issuer instances.

**Non-Goals:** A user database or admin UI, self-registration, password reset, enabling new OAuth grants or public clients, changing SSO/Redis state semantics, or changes to Hibi.

## Decisions

### Separate the canonical identity from login identifiers

Keep `identity.groups`, `identity.users`, and each user's group list as the only source of membership. Do not add a separate password-user catalog or a second membership mapping. Preserve `canonical-subject` as the identity issued to clients. Use an optional Google email entry and explicit local username and hash-reference fields for the new per-user mode. Require a Google email for Google-enabled entries and local fields for password-enabled entries; local-only entries do not need an email. Match local usernames using one documented ASCII case-insensitive rule, and reject collisions using that same normalization. Continue requiring verified upstream email for Google login, and do not infer a Google binding for an account with only local login.

Treat email claims separately from authentication and omit them when there is no configured email. Preserve established verified email claims for existing trusted Google bindings, including the legacy administrator; do not infer a verified binding from the presence of an email string or from a password match. Apply the rules consistently to access tokens, ID tokens, and UserInfo while preserving existing client claim contracts.

### Bind each local username to one secret-backed credential

Use a per-user `password-hash-env` reference to a Secret-backed environment variable, not the hash value in catalog YAML. Resolve and validate references at startup and reject missing, unsupported, or conflicting bindings. Prefer Argon2id for new hashes and retain bcrypt verification for legacy deployments. Retain the existing global local-login switch and password-work budget; reuse the browser CSRF and session protections. Resolve the submitted username to only its own credential, and keep responses for unknown usernames, password-disabled users, and incorrect passwords indistinguishable. Use bounded dummy verification for unmatched users to reduce timing differences without introducing unbounded work. Do not log or export usernames, passwords, hashes, or tokens in authentication diagnostics.

Keep the existing single-user environment configuration as a compatible mode when no per-user bindings are declared. Reject mixed legacy and per-user password modes instead of selecting one silently. After verification, create the same canonical principal as before and keep the existing client eligibility checks at authorization and code redemption. Do not add a direct password-to-token endpoint or a new grant.

### Test without using the real issuer or personal identities

Use the existing browser and state contract test harnesses with a disposable catalog and separately generated credentials for at least two local-only users with different groups. Use an isolated issuer and local test clients with no Google egress for password tests; use provider fixtures for Google compatibility. Keep fixture credentials out of Git, process arguments, and logs, and avoid provisioning users in either live cluster. Test both permitted and denied client access, including a client that requires Google, so authentication success cannot be mistaken for authorization. Cover Cloud connected and Home isolated local login behavior through the existing verification harnesses.

## Risks / Trade-offs

- A typo or ambiguous login identifier can cause a lockout → validate catalog and credential bindings on startup and rehearse changes with disposable configuration first.
- A wider password surface increases guessing and resource-exhaustion pressure → retain bounded verification work and existing ingress protections, return generic failures, and verify diagnostics do not expose credential material.
- Clients may assume an email is always present → cover the no-email claims contract with a fixture client and preserve existing Google-linked administrator claims.
- A mixed-version deployment can reject new catalog fields → introduce support before enabling the per-user catalog and keep the previous image and matching configuration together for rollback.

## Migration Plan

1. Complete and verify the Rust cutover separately. Rehearse the feature against the Rust baseline using the legacy configuration and the equivalent per-user configuration before any live rollout.
2. After operator approval, deploy the compatible image to both authorization-server instances with their existing working configuration. Verify the current administrator credentials and canonical claims before changing the catalog.
3. Stage equivalent per-user configuration and SOPS Secret references for Cloud and Home. In each rendered profile, remove legacy credential variables when enabling per-user mode and keep the administrator's current username, password hash, subject, and groups. Verify each edge before declaring convergence or relying on newly provisioned accounts.
4. On failure, restore the previous compatible catalog and Secret references first, or revert the image and its matching legacy configuration together. Recheck the existing administrator path. Keep live rollout and provisioning opt-in; this proposal does not authorize either.
