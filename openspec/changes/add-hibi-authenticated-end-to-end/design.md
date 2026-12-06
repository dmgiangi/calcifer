# Design

## Context

`add-android-hello-world-widget` supplies the Kotlin/Compose app and Glance widget. The interactive Rust issuer implements browser sessions, configured client access policy, and PKCE, but discovery and token exchange currently assume confidential clients. `add-multi-user-local-authentication` supplies separate local credentials and catalog memberships. Neither the Android proof of concept nor the isolated issuer test requires a production rollout.

## Goals / Non-Goals

**Goals:** Prove a real native sign-in and a protected server response; use the same application and server logic on the emulators and the phone; make the automated interaction and its evidence repeatable from the command line.

**Non-Goals:** Change the widget, introduce product persistence, keep refresh tokens or implement silent renewal, distribute via Play, migrate production login state, or grant these identities access to any other application.

## Decisions

### Use a public native OIDC client, not an APK-held secret

Register `hibi-android` with token endpoint auth `none`, code grant only, `S256` PKCE, exact redirects, the `hibi-users` policy, and the minimum scopes `openid` and `hibi.time.read`. Keep the issuer's existing group-policy checks at authorization and code exchange. Issue access tokens for `hibi-api`; ID tokens remain for `hibi-android`. Preserve existing confidential token authentication and machine grants; do not make absent secrets a global fallback.

Open the system browser with a standards-based native OIDC flow. Validate the pending flow's `state` and the returned ID token (including issuer, audience, expiry, and `nonce`); send only the access token to the API. Keep tokens in app memory for this slice; after process loss or expiration, let the user sign in again. A packaged client secret is not confidential, and an embedded WebView would put credential entry inside Hibi instead of the issuer's browser context.

### Separate the real test environments, not the authentication logic

- **Emulators (Android 16 / API 36 and Android 17 / API 37):** the harness starts isolated Rust issuer and API instances with disposable signing and state, plus two disposable local accounts (member and non-member). Use emulator-reachable HTTPS, normal hostname checks, and, if necessary, trust a dedicated fixture CA only in the emulator test build/browser environment. Use an exact reverse-domain callback scheme registered only with the emulator test client if an isolated verified App Link is impractical. That exercises the real browser return and PKCE but does not count as App Link verification. Use clean app and browser sessions between account scenarios. Do not reuse production DNS, keys, accounts, or state.
- **Physical phone (one Android 16):** use a reachable, approved HTTPS test deployment, separate issuer, keys, state and Hibi client registration, and a verified HTTPS App Link with Digital Asset Links bound to the installed test build's package and signing certificate. The operator selects one of the two approved household accounts at test time; sign-in is interactive using its configured method. Google can cover the second sign-in method if already configured for that test deployment and account; a local credential for the same approved identity is also valid. Only the approved membership needed for Hibi is granted in the test deployment. No canonical production issuer changes are needed.

In both cases, UI automation or the operator starts from Hibi, uses the issuer login page, follows the real callback, and reads the time through the same protected app path. A mock callback, WebView or token injection would skip the browser/issuer integration and is not acceptance evidence.

### Validate independently at the Rust API

Use a small standalone HTTP service with no database. Configure a trusted issuer and JWKS source per environment; verify the signature (RS256 with an allowlisted algorithm), exact issuer, API audience, validity window, Hibi client binding, and access-token type before checking `hibi.time.read`. Use a distinct, explicit access-token type and signed client binding for Hibi access tokens rather than inferring token type from the presence of a JWT or changing existing clients' token contracts. Do not trust a decoded token, arbitrary token-supplied key locations, user emails, or identity headers from the mobile client. API tests can use a controlled clock; runtime uses the server clock. On error, do not show a new timestamp or substitute device time.

### Verify outcomes without retaining sensitive material

Run the emulator suite from the command line with instrumentation that can interact with both the app and system browser. Verify the authorized path and the authenticated-but-not-authorized path on both OS versions. Correlate the value displayed by Hibi with the timestamp emitted by the real test API for that request; any fixture observation should expose only a request correlation value and the response timestamp, never headers or credentials. Capture screenshots after the credential entry and callback, excluding personal data, credentials and tokens. Separately test API `401` and `403` conditions at the service boundary instead of trying to inject invalid tokens through the UI.

## Risks / Trade-offs

- Browser SSO can skip the credential form or reuse the wrong account → use fresh test sessions, and make the operator verify the selected identity during the phone run.
- An emulator-only callback or trust setting could mask a broken phone configuration → keep those settings test-only and require verified App Link association with the actual phone APK and standard TLS validation.
- A correct password could be mistaken for application access → verify a valid local user with no Hibi membership, and independently verify the resource token's audience, type, client and scope.
- A test deployment could unintentionally expose household identities or broader services → require approval before provisioning or exposure, isolate keys and state, use the existing SOPS + age process for test-deployment secrets, and record outcomes without identities or credentials.

## Migration Plan

1. Bring in the prerequisites: the Hibi Android prototype, the Rust interactive issuer path, and the multi-user local login changes. The Rust issuer can run as an isolated candidate; no live cutover is needed.
2. Verify existing clients' contracts while adding opt-in public client support, then connect Android and the time API in the isolated harness and pass both emulator suites.
3. With explicit approval, prepare the phone test deployment and approved account binding, verify its HTTPS and App Link setup, and run the manual check. Roll back by removing the dedicated registrations, test routing and workload and disabling the dedicated account bindings; discard fixture state and keys. Production registrations and traffic remain unchanged.
