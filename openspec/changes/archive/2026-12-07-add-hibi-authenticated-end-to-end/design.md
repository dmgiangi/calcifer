# Design

## Context

`add-android-hello-world-widget` supplies the Kotlin/Compose app and Glance widget. The archived `add-multi-user-local-authentication` supplies separate local credentials and catalog memberships. `release-rust-native-oidc-support` owns the generic public native issuer behavior and issuer-only verification; Hibi owns its client fixture and app/API integration. Local integration tests do not require a production rollout.

## Goals / Non-Goals

**Goals:** Prove a real native sign-in and a protected server response; use the same application and server logic on the emulators and the phone; make the automated interaction and its evidence repeatable from the command line.

**Non-Goals:** Change the widget, introduce product persistence, keep refresh tokens or implement silent renewal, distribute via Play, migrate production login state, provision another deployment, or extend existing account grants.

## Decisions

### Use a public native OIDC client, not an APK-held secret

In the isolated Hibi fixture, register `hibi-android` with token endpoint auth `none`, code grant only, `S256` PKCE, exact redirects, the `hibi-users` policy (enforced at authorization and exchange), and the minimum scopes `openid` and `hibi.time.read`. Verify Hibi access tokens carry the trusted issuer, audience `hibi-api`, explicit access-token type and signed `hibi-android` client binding; ID tokens remain for `hibi-android`. The fixture callback belongs only to the isolated test registration.

For production, the shared Cloud and Home catalog initially declared `hibi-users` without assigning any members. `hibi-android` uses the same public-client grant, PKCE, scope, audience and group policy as the fixture, but accepts only `https://hibi.calcifer.tech/oauth2/callback`. There is no client secret or fixture callback. An explicit allowed group has no admin fallback, so no identity could authorize Hibi until memberships were separately approved and added. The first grant preserved the existing account's other permissions; the second account is Hibi-only with its approved sign-in method and no local login binding. The smoke uses one of these two accounts without modifying its credential bindings, groups, or access to any other app.

Open the system browser with a standards-based native OIDC flow. Validate the pending flow's `state` and the returned ID token signature and claims (including issuer, audience, expiry, and `nonce`); send only the access token to the API. Keep tokens in app memory for this slice; after process loss or expiration, let the user sign in again. A packaged client secret is not confidential, and an embedded WebView would put credential entry inside Hibi instead of the issuer's browser context.

### Separate automated fixtures from manual production acceptance

- **Emulators (Android 16 / API 36 and Android 17 / API 37):** the harness starts isolated Rust issuer and API instances with disposable signing keys and state, plus two disposable local accounts (member and non-member). Use emulator-reachable HTTPS, normal hostname checks, and trust a dedicated fixture CA only in the emulator test build/browser environment. An exact reverse-domain callback scheme registered only with the fixture exercises real browser return and PKCE but does not count as App Link verification. Use clean app and browser sessions between scenarios. No automated harness, browser, or API test targets production endpoints or reuses production credentials, keys, or state.
- **Physical phone (one Android 16 / API 36):** the owner runs a manual production smoke on the already approved `https://auth.calcifer.tech` issuer and the Cloud-only `https://hibi.calcifer.tech` API. Digital Asset Links must bind the exact callback to the installed owner APK's package and dedicated signing certificate. Use normal TLS and Android domain verification; no fixture trust, fixture callbacks, generic debug signing, or App Link override. The owner selects either already approved account and uses its configured method interactively. No additional deployment, cluster changes, or account binding is needed.

Both paths start in Hibi, use the real issuer login page, follow the callback, and request time through the protected app path. A mock callback, WebView or token injection would skip the browser/issuer integration and is not acceptance evidence.

### Validate independently at the Rust API

Use a small standalone HTTP service with no database. Configure a trusted issuer and JWKS source per environment; verify the signature (RS256 with an allowlisted algorithm), exact issuer, API audience, validity window, Hibi client binding, and access-token type before checking `hibi.time.read`. Use a distinct, explicit access-token type and signed client binding for Hibi access tokens rather than inferring token type from the presence of a JWT or changing existing clients' token contracts. Do not trust a decoded token, arbitrary token-supplied key locations, user emails, or identity headers from the mobile client. API tests can use a controlled clock; runtime uses the server clock. On error, do not show a new timestamp or substitute device time.

### Verify outcomes without retaining sensitive material

Run the emulator suite from the command line with instrumentation that can interact with both the app and system browser. Verify the authorized path and the authenticated-but-not-authorized path on both OS versions. Correlate the value displayed by Hibi with the timestamp emitted by the real fixture API for that request; fixture evidence may include a generated request correlation value and response timestamp, never headers or credentials. Capture only non-sensitive app screenshots after the browser flow. Test API `401` and `403` conditions at the isolated service boundary instead of injecting invalid tokens through the UI.

On production, the owner confirms sign-in, return to Hibi, and that **Get server time** displays a value. Record the outcome and any retry, not an exact timestamp comparison or screenshot. Do not collect passwords, account identifiers, tokens, authorization codes, callback URLs with query strings, or secret-bearing headers or bodies in logs or artifacts. Keep managed issuer secrets in the existing SOPS + age process and the private APK signing key protected outside the repository.

## Risks / Trade-offs

- Browser SSO can skip the credential form or reuse the wrong account → use fresh test sessions, and make the operator verify the selected identity during the phone run.
- An emulator-only callback or trust setting could mask a broken phone configuration → keep those settings test-only and require verified App Link association with the actual phone APK and standard TLS validation.
- A correct password could be mistaken for application access → verify a valid local user with no Hibi membership, and independently verify the resource token's audience, type, client and scope.
- A production smoke could expose real identities or affect unrelated services → keep it owner-operated with the approved least-privilege Hibi grants, no production automation, and outcome-only evidence. Treat an unavailable response as a failed attempt; record any subsequent owner-observed success separately without speculating about the cause.

## Migration and Rollback

1. Bring in the Hibi Android prototype and isolated Rust issuer with the archived multi-user source and public-client behavior owned by `release-rust-native-oidc-support`. Verify the Hibi fixture registration, token contract, Android and API integration on both emulators. Standalone issuer and existing-client regression checks belong to the issuer release.
2. After the issuer release was accepted and archived, production changes went through separate approvals: the Cloud-only backend activation, shared catalog registration with no members, two limited membership grants, and Cloud-only Android association. Flux applied the approved revisions. There was no broader issuer cutover, and Home did not gain Hibi hosting. See [handoff.md](handoff.md) for the commits and evidence.
3. Use that existing production state for the single owner-operated phone smoke after the emulator gate. Do not provision or tear down infrastructure for the smoke. Any later rollback requires its own approval and must target only the affected Hibi change: use `app/hibi-backend/OPERATIONS.md` for Cloud backend or App Link rollback, and a scoped catalog change if an approved Hibi grant must be withdrawn. Do not roll back the issuer, unrelated identities or grants, Home resources, or unrelated workloads.
