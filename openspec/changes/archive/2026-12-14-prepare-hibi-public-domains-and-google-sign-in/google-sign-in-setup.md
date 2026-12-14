# Google Sign-In setup for the owner APK

Configure a dedicated Google Cloud project or dedicated Hibi OAuth clients in
Google Auth Platform. This is separate from Play Console and from the Calcifer
Authorization Server registration. Where the consent screen uses External /
Testing, verify the intended test-account configuration. This Google setting is
separate from Hibi's production signup policy. Once the Hibi operator enables
open signup, normal verified Google sign-in creates a fresh Hibi account without
an activation code, Calcifer sign-in or account transfer.

## Branding and clients

- App name: Hibi. Use `https://hibi.calcifer.tech/` as the homepage and
  `https://hibi.calcifer.tech/privacy` as the privacy notice. Use the approved
  Hibi support mailbox. Request sign-in identity only, not permission for
  Google APIs or Google refresh tokens.
- Create an **Android** OAuth client with package `tech.calcifer.hibi`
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
- Keep the existing Web client when replacing the pilot Android registration.
  Verify that the backend's `HIBI_GOOGLE_ANDROID_CLIENT_ID` matches the public ID
  of the `tech.calcifer.hibi` Android client before owner acceptance; update it
  only if it differs. Do not change the Web client audience. Keep both production
  IDs separate from test fixtures. Automated tests use synthetic assertions and
  never contact Google's production sign-in.

## Dependency and network review

Android's stable candidates are `androidx.credentials:credentials:1.6.0`,
`androidx.credentials:credentials-play-services-auth:1.6.0`, and
`com.google.android.libraries.identity.googleid:googleid:1.2.1`. Approve the
additions before changing Gradle. The backend reuses `jsonwebtoken` for signature
verification. `ureq` 3.5.0 with Rustls and bundled WebPKI roots was approved only
for fetching public keys. The backend performs a fixed HTTPS GET to
`https://www.googleapis.com/oauth2/v3/certs` (the endpoint named by Google's
OpenID discovery document). It does not fetch discovery, follow redirects, use
ambient proxies, send credentials, or fetch on an untrusted sign-in request.
The worker caps the response at 64 KiB and the request at 10 seconds. It refreshes
periodically, retaining the last valid set only until its original expiry. Key
freshness is `max-age` minus `Age`, capped at six hours. New Google assertions
fail closed while there are no fresh keys; Hibi session checks do not depend on
the worker.

### Cloud egress candidate (not deployed)

The unreferenced `clusters/calcifer-cloud/apps/hibi-google-keys-candidate/`
Kustomization is approved for preparation and local review only. It does not
change either cluster inventory or enable Google login. Envoy accepts only
HTTP/1.1 CONNECT to `www.googleapis.com:443` and uses a static DNS cluster for
that same host and port; the caller cannot choose a different upstream. The
proxy does not terminate TLS, so it cannot restrict paths on that host. The
backend validates Google TLS and is what limits requests to the JWKS path.

The candidate permits Hibi backend pods to connect only to the namespace-local
proxy for this path. The proxy accepts ingress from Hibi backend pods only. Only
the proxy gets TCP/443 egress from this candidate; DNS egress is scoped to
CoreDNS. Kubernetes NetworkPolicy does not restrict TCP/443 to DNS names, so
Envoy's exact CONNECT match and fixed upstream assignment are required. The
backend still needs an existing, separately reviewed CoreDNS allowance to
resolve the proxy Service; the candidate does not add backend DNS or direct
Internet access.

After separate rollout approval, the backend proxy setting would be
`HIBI_GOOGLE_KEYS_PROXY=http://hibi-google-keys-proxy.hibi.svc.cluster.local:3128`.
Before enabling it, review the composed policies and verify that the allowed
CONNECT works and that alternate hosts, ports, non-CONNECT requests, and direct
backend Internet egress are rejected. Render the candidate independently with
`kubectl kustomize clusters/calcifer-cloud/apps/hibi-google-keys-candidate`.
Applying or referencing the candidate from a live inventory, making live
Google requests, and owner sign-in remain separately gated.

References: [Android Credential Manager](https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation),
[Google OpenID discovery](https://accounts.google.com/.well-known/openid-configuration),
[Google server verification](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token).
