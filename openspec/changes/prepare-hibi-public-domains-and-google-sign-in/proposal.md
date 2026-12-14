# Proposal

## Why

Calcifer Studio and Hibi need public sites that are distinct from the private Homepage dashboard and from Hibi's API. Before any Play distribution, Hibi should use Google directly as its sole sign-in provider without depending on the shared Calcifer Authorization Server or changing who owns existing Shopping data.

## What Changes

- Serve a small, static Calcifer Studio site at `https://calcifer.tech` and a public Hibi product site with support and an accurate privacy notice at `https://hibi.calcifer.tech`. Link the notice from Android. Do not publish a Play link that is not yet available.
- Move the authenticated Homepage to `https://dashboard.calcifer.tech` on both clusters. Preserve the existing split-horizon access model and Homepage's Calcifer OIDC login; change the exact callback and LAN DNS along with the hostname.
- **BREAKING:** Make `https://api.hibi.calcifer.tech` the sole Hibi API and catalog origin after cutover. Remove the previous `/api/v1` routes from `hibi.calcifer.tech` without redirects or permanent aliases. Keep the public Android association on `hibi.calcifer.tech` separate from login.
- **BREAKING:** Replace Hibi's Calcifer authorization-code login with Android Sign in with Google via Credential Manager. Hibi validates Google's identity assertion and issues its own app sessions; it does not accept a Google ID token as a resource API credential. Remove Hibi's Calcifer client and token trust after migration, not the shared issuer used by other services.
- Prove each migrated user's old and new identity before binding the Google subject to the existing Hibi account; preserve account IDs, spaces, carts, archive history and personal cart order. Do not link by email. Keep admission limited to explicitly approved users during preparation.
- Adopt `io.calcifer.hibi` as the first distribution application ID. Install the new signed owner APK alongside `io.calcifer.hibi.demo.phone` for account migration, then verify the complete flow before retiring the old installation. Play Console submission, Play App Signing enrollment, test track rollout, public registration and the account-deletion workflow are not part of this change; document the remaining review prerequisites instead of claiming store readiness.

## Capabilities

### New Capabilities

- `calcifer-public-sites`: Public Calcifer Studio and Hibi sites, canonical HTTPS host boundaries, and public support and privacy information.

### Modified Capabilities

- `homepage-dashboard`: New canonical private hostname, preserving split DNS and Calcifer OIDC.
- `hibi-authenticated-end-to-end`: Direct Google sign-in and isolated verification; Hibi session and production cutover contract replace Calcifer login.
- `hibi-account-identities`: Verified Google bindings and authorized migration without changing existing Hibi account IDs.
- `hibi-android-build-and-verification`: Keep the signed package and variant isolation while replacing the browser login fixture and separating Digital Asset Links from Google sign-in.

## Impact

Affects Cloud Traefik, certificates and static sites; Cloud and Home Homepage and shared issuer configuration; public Azure DNS and the Home router's static DNS; Hibi Android and backend identity/session contracts, PostgreSQL migrations, and integration verification. Existing Shopping data, published catalog revisions and the owner signing identity are retained. The new Android application ID uses its own local app storage and widget instance. Approval is required before dependency additions, DNS or production changes, account linking in production, and owner-device updates.
