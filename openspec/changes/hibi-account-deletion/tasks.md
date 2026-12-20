# Tasks

## 1. Backend identity and deletion

- [x] 1.1 Define the deletion HTTP contract and add forward PostgreSQL migrations for retired accounts and scoped web credentials. Verify startup from an empty disposable database and upgrade from the existing schema, preserving all unrelated data and the existing `POST /api/v1/account` contract.
- [x] 1.2 Implement Google OpenID Connect Authorization Code with PKCE S256 for bound accounts only, with dedicated audience, single-use browser-bound state, nonce verification, scoped cookie expiry, rate limits, and no-store responses. Exercise valid, wrong-audience, expired, replayed and unbound requests through the router; verify signup open and closed both leave unknown subjects unprovisioned and a web grant cannot call protected Shopping APIs.
- [x] 1.3 Implement the shared authenticated `DELETE /api/v1/account` operation and transaction, including identity and admission removal, all-device revocation, membership closure, personal preferences and pending invitation revocation. Verify expired or different-account input cannot mutate state, two concurrent requests do not duplicate side effects, and concurrent sign-in, refresh, invite acceptance and Shopping writes cannot restore retired data. Verify a new eligible registration receives a different UUID with no inherited state.
- [x] 1.4 Apply the shared data and archive rules in the deletion transaction. Share one atomic space purge between voluntary leave and account deletion when the last active membership ends. Verify that both paths remove the space, memberships, invitations, carts, items, positions and private archive rows; verify join/departure races, rollback on failure, redaction in surviving spaces, and unchanged ordinary item/cart archival.

## 2. Durable intent and restore

- [x] 2.1 Persist the minimum authorized account and space deletion records independently of PostgreSQL snapshots and reconcile against the original UUIDs. Prove with injected failures before journal persistence, before the transaction commits, and before the acknowledgement that no false success is returned and recoverable intents converge without targeting later accounts or spaces.
- [x] 2.2 Implement the restore fence, reconciliation check and operator procedure, including verification of the existing snapshot retention policy and disposal of deletion records once all relevant snapshots expire. Rehearse restoring a pre-deletion dump into isolated PostgreSQL; verify the old identity, sessions, personal data and deleted spaces do not return, unrelated data remains usable, and missing or stale journal coverage prevents public startup of the restored service.

## 3. Android

- [x] 3.1 Add localized **Elimina account** / **Delete account** as the fourth wheel item and its compact fallback and use the native Hibi confirmation from the Android mockup. Verify the accessible tap path and the action order at normal and increased font scale, in light and dark themes; cancel and Android Back must not submit or launch a browser.
- [x] 3.2 Wire confirmation to the shared deletion operation via the current Hibi session. Verify pending and unknown outcomes do not report success or duplicate submission, confirmed completion clears account-scoped credentials and UI state without changing language or theme, and late replies or process restart cannot restore the deleted session.

## 4. Public Hibi site

- [x] 4.1 Convert `app/hibi/website` to a locked React + TypeScript + Vite build, retaining visual styling, canonical metadata and public HTML for `/`, `/support` and `/privacy`. Build the production site image and verify cold navigation, correct built assets, public links, the read-only nonroot runtime and 404s for private and retired paths.
- [x] 4.2 Add the **Accedi** entry and `/delete-account` portal with Google verification and only **Cancella account** in the signed-in view. Follow the included desktop and mobile mockups. In a browser verify the direct route without Android, missing-account and expired-grant errors, keyboard focus and cancellation, duplicate-click protection, unknown outcomes, successful deletion, and no Google or Hibi credentials exposed to JavaScript.
- [x] 4.3 Update Hibi privacy and support entry points with the verified scope and retention rules. Render the Cloud-only site and API manifests; verify routes for direct links and Vite assets, exact-origin CORS, narrow portal security policy and unchanged public/private host boundaries. Do not edit active production image pins or OAuth settings.

## 5. Acceptance and handoff

- [x] 5.1 Run the existing Rust contract suite, Android 16/17 integration and a desktop/mobile browser acceptance run against a disposable backend. For both entry points, demonstrate that cancellation sends no deletion request, a completed request invalidates a session on another device, a remaining member retains eligible shared data, and a later eligible signup gets a fresh account.
- [x] 5.2 Prepare the rollout checklist with the actual OAuth redirect URI validation, isolated restore evidence, an authorized disposable-identity HTTPS smoke and the Play Console URL `https://hibi.calcifer.tech/delete-account`. Verify the checklist requires separate approvals before publishing/deploying or entering the URL in Play Console; do not run the live rollout or submission in this change.
