# Proposal

## Why

Calcifer Studio and Hibi need public sites that are distinct from the private Homepage dashboard and from Hibi's API. Before any Play distribution, Hibi should use Google directly as its sole sign-in provider without depending on the shared Calcifer Authorization Server or changing who owns existing Shopping data.

## What Changes

- Serve a small, static Calcifer Studio site at `https://calcifer.tech` and a public Hibi product site with support and an accurate privacy notice at `https://hibi.calcifer.tech`. Link the notice from Android. Do not publish a Play link that is not yet available.
- Move the authenticated Homepage to `https://dashboard.calcifer.tech` on both clusters. Preserve the existing split-horizon access model and Homepage's Calcifer OIDC login; change the exact callback and LAN DNS along with the hostname.
- **BREAKING:** Make `https://api.hibi.calcifer.tech` the sole Hibi API and catalog origin after cutover. Remove the previous `/api/v1` routes from `hibi.calcifer.tech` without redirects or permanent aliases. Retire the legacy Android association with its browser callback; new App Links are out of scope.
- **BREAKING:** Replace Hibi's Calcifer authorization-code login with Android Sign in with Google via Credential Manager. Hibi validates Google's identity assertion and issues its own app sessions; it does not accept a Google ID token as a resource API credential. Remove Hibi's Calcifer client and token trust after migration, not the shared issuer used by other services.
- **BREAKING:** Start the owner on a fresh Google-only Hibi account. Do not link or copy legacy accounts, memberships or carts. Leave historical rows intact; a database reset is not needed. Allow fresh registration at Google sign-in when explicitly enabled, without activation codes or inherited memberships.
- Adopt `tech.calcifer.hibi` as the first distribution application ID. Install the new signed owner APK alongside `io.calcifer.hibi.demo.phone`, then verify direct Google sign-in before withdrawing Hibi's legacy routes. Play Console submission, Play App Signing enrollment, test track rollout and the account-deletion workflow are not part of this change; document the remaining review prerequisites instead of claiming store readiness.

## Capabilities

### New Capabilities

- `calcifer-public-sites`: Public Calcifer Studio and Hibi sites, canonical HTTPS host boundaries, and public support and privacy information.

### Modified Capabilities

- `homepage-dashboard`: New canonical private hostname, preserving split DNS and Calcifer OIDC.
- `hibi-authenticated-end-to-end`: Direct Google sign-in and isolated verification; Hibi session and production cutover contract replace Calcifer login.
- `hibi-account-identities`: Verified Google bindings and optional public registration without modifying legacy account IDs.
- `hibi-android-build-and-verification`: Keep the signed package and variant isolation while replacing the browser login fixture. Google sign-in does not require App Links.

## Impact

Affects Cloud Traefik, certificates and static sites; Cloud and Home Homepage and shared issuer configuration; public Azure DNS and the Home router's static DNS; Hibi Android and backend identity/session contracts, PostgreSQL migrations, and integration verification. Existing Shopping data, published catalog revisions and the owner signing identity are retained. The new Android application ID uses its own local app storage and widget instance. Approval is required before dependency additions, DNS or production changes, owner activation in production, and owner-device updates.
