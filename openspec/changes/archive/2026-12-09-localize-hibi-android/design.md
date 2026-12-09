# Design

## Context

Hibi renders its native UI in a single Compose `:app` module. Some English strings are view labels or accessibility semantics; others are stored as already-rendered auth, spaces, or shopping messages. The Glance widget already loads an Android string resource. The Rust backend separates public asset serving from API routes that handle private data and set `no-store`. The initial catalog rollout used exact Cloud Traefik route rules. The approved Cloud overlay now routes the Hibi host to the backend (commit `19d16a8`), subject to the path and method restrictions below. The published backend image contains the compiled binary rather than the source tree.

## Goals / Non-Goals

**Goals:**
- Keep one reviewable source for the Android snapshot and the bytes served by the backend.
- Make catalog validation independent of the auth session and presentation updates independent of navigation and form state.
- Make revisions reproducible and keep both transport and content failures off the foreground UI path.

**Non-Goals:**
- A translation CMS, a remote rendering or feature-flag mechanism, or changes to OIDC, private APIs, signing, or user data.
- A new Android Gradle module, Rust service, independent publishing infrastructure, or new external runtime dependency for this change.

## Decisions

### Share catalog data, not platform code

Keep UTF-8 `en.json` and `it.json` catalog files under `app/hibi/localization/`. Each complete document contains `locale`, `schemaVersion`, `revision`, and `messages`; the pair must agree on format and revision. Android copies these documents into APK assets with tracked inputs, and Cargo embeds the same documents in the binary. No independently maintained copies are generated into source directories, and the runtime Docker build context need not expand. Keep Android lookup and cache code in `:app`, and keep the HTTP handler in the existing Rust binary. A separate Gradle module would not share anything with Rust; fetching translations at build time would make builds depend on a remote service.

Validate the source pair for exact key parity, matching parameter types, valid templates, supported plural forms and bounded size. Keep keys stable and separate from English wording; a change to a key's meaning or parameter contract should use a new key. A published revision identifies immutable content for both languages, including when only one language has changed. Enforce that in the publication checks against the published source revision; Git preserves the content for reproducing or restoring it. Do not expose a history API for the initial change.

### Resolve locale and text at the Android presentation boundary

Use Android's per-app language support (the existing minimum is API 36), advertising Italian and English, and use the ordered effective preferences to select the first matching base language. Treat the app override as installation-local, not as account data. Android resource qualifiers cover widget and Android-managed metadata. Keep the Hibi brand and technical IDs unchanged. The Account wheel opens a modal with Follow system, English, and Italiano, marking the current Android override. Selecting a language applies it and closes the modal; cancellation does not write it. Write through `LocaleManager.applicationLocales` (an empty list means Follow system), not a second app preference. Reuse the activity's locale configuration callback to switch the catalog in place and revalidate it. The modal is a sibling of the current section so the section, active space, and Shopping accordion survive the switch.

Represent UI messages in state as stable keys with typed arguments, not formatted strings. Resolve them in Compose against observable active catalog state, including accessibility labels. Use Android's ICU message formatting with a documented subset of named arguments and cardinal plurals to avoid an extra library; validate patterns and parameter compatibility before use. The same-language bundled snapshot provides both the known key and parameter contracts and the fallback wording. Ignore unknown remote keys so old apps can read newer catalogs; tolerate missing known keys by looking up their bundled translations. Reject a candidate if a known pattern violates its parameter contract. Render only text, never markup, actions, or URLs supplied by a catalog. User values are formatting arguments, not patterns. Generating native resources for every dynamic string instead would still require a separate runtime lookup to apply downloaded updates.

### Serve one explicit public representation per locale

Add the handler on the public side of the Rust router, outside the private API's `no-store` middleware. Use exact query locale selection (`it` or `en`) rather than `Accept-Language`, so there is no language negotiation or implicit fallback in a shared cache. Serve JSON with `Content-Language`, a stable per-representation `ETag`, and `Cache-Control: public, no-cache` to allow storage while requiring revalidation. Honor conditional GET and return the validator on `304`. The current `calcifer-cloud` Traefik overlay forwards the Hibi HTTPS host to the Hibi backend, excluding `/healthz` and `/oauth2/callback` and their descendant paths. It forwards only GET for the exact paths `/api/v1/i18n/android`, `/.well-known/assetlinks.json` (Android App Links), and `/api/v1/time`. For requests that reach Hibi, Axum enforces route matching, allowed methods, and access permissions; protected APIs still require authorization.

Android uses a credential-free GET against the configured Hibi API origin, with normal TLS, no redirects or cookie sharing with sign-in, bounded body size and timeouts, and no attempt to renew a session for catalog failures. The offline design variant has no catalog transport. Cloud and production endpoints are not used by automated tests.

### Revalidate once per foreground entry, then activate atomically

Keep a private cache per API origin, catalog locale, and supported schema, storing the payload and its validator as one atomic record. On process start or an effective language change, compare the valid cached revision and bundled revision and use the newest, defaulting to the bundle for a missing or corrupt cache. Initiate a conditional GET when the configured app enters the foreground, including cold launch, or when its active language changes. Reuse an in-flight check for the same locale and supersede checks for the former locale. Screen navigation and authenticated content refresh do not initiate a catalog request.

Accept only a newer valid payload for the requested locale and supported schema. Finish the atomic write before exposing the revision to Compose. A late result must not activate an obsolete locale; a `304` or unusable response is a no-op. Retain no retry loop or visible loading/error state for background translation checks. Recomposition from a new revision must not turn text into a screen identity or reset navigation, selection or drafts. Fetching both languages or waiting for the network before first render adds work without improving availability.

## Risks / Trade-offs

- Scattered literals or narrow labels are missed → inventory signed-out and signed-in screens, chooser titles, and semantics; test longer Italian labels, plural messages, and dialog controls alongside existing offline and UI checks.
- A mixed-version backend rollout can return different revisions → never downgrade an accepted client revision; use an explicit higher revision to undo wording, not an older image alone.
- An older app receives unfamiliar keys or incompatible patterns → ignore unknown keys, validate known templates, and retain a same-language local fallback. A breaking future format must not be activated by old apps.
- Text publication still requires a backend release → use the existing immutable release workflow and document revision ownership. Defer independent asset publishing until that operational cost is demonstrated.

## Migration Plan

1. Introduce the first complete pair of catalogs, package it in both artifacts, and validate with isolated backend and Android checks.
2. Publish the owner-approved backend release from `master`, verify anonymous access to the tested `linux/amd64` manifest, then promote that pinned digest in the active Cloud Hibi backend overlay. The initial rollout also promoted an exact catalog GET ingress rule; the current overlay preserves the exact GET contract within its host-wide rule. Reconcile the existing Flux inventory; leave the issuer, database, migrations, backup, and Home configuration untouched.
3. Verify production readiness and that the running pods use the promoted image. Over normal public HTTPS compare both unauthenticated catalog responses to the published source and check their conditional `304`s, unchanged protection on `/api/v1/spaces`, and nonexposure of `/healthz` and `/oauth2/callback`. Record the publication and rollout evidence. APK distribution, signing changes, and physical-device actions remain out of scope.
4. For a wording rollback, restore the previous text into both source documents, assign a new higher revision, and publish again. For a service rollback, restore the previous accepted backend image pin and, if necessary, overlay routing; keep persistent services intact. The APK continues with its last valid snapshot or cache if the catalog is unavailable.
