# Proposal

## Why

Release the Rust Authorization Server's opt-in public native OIDC support independently so that the issuer can be verified, deployed, and the change closed before any Hibi activation. The next image also includes the already archived multi-user local authentication source at `b9bef15`; releasing it does not reopen that change or migrate the live catalog.

## What Changes

- Take ownership of the generic Rust public-client delta from `add-hibi-authenticated-end-to-end`: explicit token authentication method `none`, authorization code only, exact redirects, mandatory `S256` PKCE, one-time redemption, and configured interactive policy at authorization and exchange. Verify it with standalone issuer tests using synthetic clients, independently of Hibi.
- Build and smoke a reviewed Rust source revision, then publish the exact tested `linux/amd64` image through the existing release workflows. After offline compatibility and exact rollback rehearsal and explicit deployment approval, promote the same verified registry manifest digest to Cloud and Home in one image-only GitOps commit.
- Keep the live catalog, accounts, clients, login methods, scopes, DNS/TLS, Secrets/JWKS signing keys, and Redis configuration and state unchanged. Verify both Flux reconciliations and existing client behavior, including operator-run interactive checks where relevant; restore the exact prior Rust digest on service regression. No Java cutover or rollback.
- Do not register or activate a Hibi production client, account/group binding, or backend. Hibi retains its app/API integration, fixture registration and token contract, and separately approved phone-test and production-activation boundaries.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `declarative-oidc-clients`: Add opt-in Rust public native clients and their token and policy contract without changing confidential or machine clients.

## Impact

The source delta is in `authorization-server/`; the only deployed edits are the Cloud and Home Authorization Server image patches. Existing `authorization-server-release-delivery` workflows and rollback conventions apply unchanged. No Android/backend, live identity, routing, or state changes are part of this release. Review the source, candidate/publication evidence, and image-only deploy commit separately; sync and archive only after release acceptance.
