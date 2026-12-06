# Tasks

## 1. Prerequisites and Native OAuth Client

- [ ] 1.1 Verify that the Hibi Android prototype builds and that an isolated Rust Authorization Server can complete interactive authorization with independent local credentials and catalog group policies. Record the applicable prerequisite changes; do not require a production cutover.
- [ ] 1.2 Add explicit public native registration and discovery to the Rust issuer. Verify configuration and flow tests cover `none`, required `S256` PKCE, exact redirect binding, and rejection of invalid public registrations or unintended grant types; run the existing confidential browser and machine authentication contracts.
- [ ] 1.3 Verify the Rust issuer's public-client code exchange and Hibi registration with issuer tests covering no-secret exchange, wrong client/redirect/verifier, code reuse, group denial and policy recheck, and a Hibi access token with the expected issuer, audience, type, client binding and scope, distinct from the ID token.

## 2. Rust API and Android Client

- [ ] 2.1 Add the time service under `app/hibi-backend/` and wire issuer/JWKS trust. Run API tests for RFC 3339 UTC server time, `401` for missing or invalid tokens (including wrong issuer, audience, client, expiry or type), and `403` for missing `hibi.time.read`, with no timestamp in denied responses.
- [ ] 2.2 Add native sign-in to `app/hibi-android/` through the system browser, with environment-specific callbacks and no embedded secret. Verify app tests cover successful return, cancellation, invalid response, and clearing an expired app session without accessing the signed-in screen.
- [ ] 2.3 Connect the time request and display to the authenticated API, preserving the Glance widget. Verify app tests show the returned UTC instant, do not substitute the device clock on API failure, and preserve the widget's unauthenticated launch behavior.

## 3. Automated End-to-End Acceptance

- [ ] 3.1 Provide a documented command-line harness that starts real isolated Rust services with two disposable local fixture users, TLS, and separate signing/state. Verify setup and teardown are repeatable and require neither Google access nor production data, endpoints, or credentials.
- [ ] 3.2 Drive system-browser username/password entry, callback, code exchange, and protected time retrieval for the fixture member on Android 16 and 17. Assert that the visible UTC value matches the real API response for the request and collect pass/fail results and non-sensitive screenshots.
- [ ] 3.3 Run the valid-password non-member flow on both emulator versions from clean sessions. Verify the issuer denies Hibi and that no successful app session or protected timestamp is shown. Review test output and screenshots for accidental credential, token, or account-data exposure.

## 4. Physical-Device Acceptance

- [ ] 4.1 Document and, only after explicit approval, prepare the reachable test deployment and the binding for the selected approved household identity. Verify separation from production, HTTPS for issuer and API, SOPS + age handling for any managed secrets, and Android App Link association for the actual phone test APK. Document teardown.
- [ ] 4.2 After both emulator runs pass, have the owner install the test APK on one authorized physical Android 16 phone and sign in interactively using either approved account. Verify browser return through the verified App Link and a real protected time response shown by Hibi. Record the outcome without personal account identifiers, credentials, or tokens; leave the task open if the deployment or operator is unavailable.
