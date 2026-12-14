# Google Sign-In setup for the owner APK

Configure a dedicated Google Cloud project or dedicated Hibi OAuth clients in
Google Auth Platform. This is separate from Play Console and from the Calcifer
Authorization Server registration. Keep sign-in limited to the owner while
validating migration. Where the consent screen uses External / Testing, add
only the intended Google test account. This does not grant access in Hibi;
the backend still requires independent account linkage and explicit admission.

## Branding and clients

- App name: Hibi. Use `https://hibi.calcifer.tech/` as the homepage and
  `https://hibi.calcifer.tech/privacy` as the privacy notice. Use the approved
  Hibi support mailbox. Request sign-in identity only, not permission for
  Google APIs or Google refresh tokens.
- Create an **Android** OAuth client with package `io.calcifer.hibi`
  and the **SHA-1 certificate fingerprint** of the established owner signer:
  `61:B2:25:55:75:A5:6F:DB:DE:E6:F2:2B:23:54:7F:FC:D9:CF:43:D0`.
  This fingerprint was verified against the legacy signed owner APK. Do not
  register the legacy package `io.calcifer.hibi.demo.phone` for Google Sign-In. Do not use a
  debug key or substitute the SHA-256 fingerprint in the Android client's
  SHA-1 field.
- Create a **Web application** OAuth client in the same Google project. Its
  public client ID is the server client ID in Credential Manager and the exact
  expected `aud` on the Hibi backend. This native ID-token flow does not use a
  Hibi browser callback or a web client secret. Do not share a client secret,
  OAuth JSON download, keystore, or token.
- Keep both production IDs separate from test fixtures. Automated tests use
  synthetic assertions and never contact Google's production sign-in.

## Dependency and network review

Android's stable candidates are `androidx.credentials:credentials:1.6.0`,
`androidx.credentials:credentials-play-services-auth:1.6.0`, and
`com.google.android.libraries.identity.googleid:googleid:1.2.1`. Approve the
additions before changing Gradle. Reuse the backend's existing `jsonwebtoken`
for the signature verifier. The Google discovery document advertises
`https://www.googleapis.com/oauth2/v3/certs` for rotating public keys. Review a
Cloud-only egress path restricted to that host and a fetcher that requests only
that fixed URL without redirects before granting network access. Retain the
existing backend deny-by-default egress policy until the review is complete.

References: [Android Credential Manager](https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation),
[Google OpenID discovery](https://accounts.google.com/.well-known/openid-configuration),
[Google server verification](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token).
