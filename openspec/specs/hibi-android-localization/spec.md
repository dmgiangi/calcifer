# Hibi Android localization

## Purpose

Make Hibi's Android interface usable in Italian and English without connectivity and allow installed apps to receive newer wording from a public catalog without an APK update.

## Requirements

### Requirement: Android renders Hibi in Italian or English from first launch

Hibi SHALL use the language selected for Hibi in Android Settings, when set, or the first supported language in Android's ordered system language preferences. Regional variants of Italian and English SHALL resolve to `it` and `en` respectively for catalog selection. Hibi SHALL use English when no preferred language is supported. Both languages SHALL ship with a complete snapshot available before sign-in and without connectivity. The language SHALL NOT depend on the Hibi account. System-managed labels, including the widget, SHALL remain usable from packaged Android resources.

#### Scenario: An Italian device launches Hibi offline for the first time
- **WHEN** Hibi has no local download and the device prefers Italian with no app override
- **THEN** the signed-out screen SHALL show Italian text without waiting for a network request

#### Scenario: An Android preference overrides the system language
- **WHEN** the system prefers Italian and the user selects English for Hibi in Android Settings
- **THEN** Hibi SHALL show English without changing the system language or the Hibi account

#### Scenario: No preference matches a supported language
- **WHEN** none of Android's preferred languages resolve to Italian or English
- **THEN** Hibi SHALL display its English UI

### Requirement: A signed-in user can choose the Android app language from Account

The Account wheel SHALL offer a localized Language action that opens a dialog with Follow system, English, and Italiano. The dialog SHALL mark the current Android per-app language choice and allow dismissal without changes. A selection SHALL update that same Android per-app preference, close the dialog, and apply the effective language from the local catalog without requiring connectivity. Follow system SHALL clear the override. The selection SHALL NOT change the device language, sign the user out, reset the active section or space, or collapse an open Shopping cart.

#### Scenario: Select Italian from the Account wheel
- **WHEN** a signed-in user viewing an open cart in English opens Account, selects Language, and chooses Italiano
- **THEN** Hibi SHALL display Italian without leaving the active section or space or collapsing the cart
- **AND** Android Settings SHALL report Italian for Hibi without changing the system language

#### Scenario: Inspect or clear the override from the same dialog
- **WHEN** the user reopens the dialog after selecting Italiano
- **THEN** Italiano SHALL be marked selected; canceling SHALL leave it selected
- **AND** selecting Follow system SHALL clear the override and use the first supported system language

### Requirement: Hibi localizes complete native messages and preserves user content

Hibi SHALL localize its app-owned UI text, including buttons, errors and validation, dialog and share chooser labels, status messages, and accessibility labels, in signed-out and signed-in screens. Text with values SHALL use complete locale-specific templates with reorderable arguments and locale-appropriate plurals. Hibi SHALL continue to interpret API error codes and SHALL NOT display arbitrary backend error details as UI copy. Hibi SHALL NOT translate or rewrite user content, invitation codes, or text owned by the external sign-in page.

#### Scenario: Shopping shows localized counts and messages
- **WHEN** a user views empty, single-item, and multi-item cases and opens a confirmation dialog for a named cart
- **THEN** visible text and accessibility labels SHALL use the selected language and appropriate plural forms without modifying the cart name or contents

#### Scenario: A protected API returns a known error
- **WHEN** the API reports a known error such as `space_name_conflict`
- **THEN** the native UI SHALL display the corresponding localized message rather than the raw code or a backend detail

### Requirement: The backend serves a revisioned public Android catalog

The Hibi API SHALL serve `GET /api/v1/i18n/android?locale=it` and the equivalent `en` URL over HTTPS with no authentication. The response SHALL contain only public UI catalog data, identify the requested locale, and carry a publication revision and independent format version. A publication SHALL give both languages the same immutable revision and successive publications SHALL increase it; restoring older wording SHALL publish a new higher revision. The endpoint SHALL support a cacheable response with an `ETag` and a bodyless `304 Not Modified` for a matching `If-None-Match`. Unsupported locales SHALL return `404`; a missing or ambiguous locale parameter SHALL return `400`. The `calcifer-cloud` ingress overlay SHALL route the existing Hibi HTTPS host to the Hibi backend, excluding `/healthz` and `/oauth2/callback` and their descendant paths. The exact paths `/api/v1/i18n/android`, `/.well-known/assetlinks.json` (Android App Links), and `/api/v1/time` SHALL be GET-only at ingress. Axum SHALL enforce route matching, allowed methods, and access permissions for forwarded requests, including the existing authorization on protected APIs.

#### Scenario: A signed-out client retrieves and revalidates a catalog
- **WHEN** a client without cookies or a token requests the Italian catalog and repeats the request with its response validator while the catalog is unchanged
- **THEN** the API SHALL return the Italian JSON first and a bodyless `304` on the repeat request

#### Scenario: A publication is rolled back
- **WHEN** an operator republishes the wording from a previous release
- **THEN** both locale responses SHALL carry a new revision higher than the one being corrected

#### Scenario: No other resource is opened by the catalog route
- **WHEN** a client requests an unsupported locale, uses a method other than GET on the exact catalog path, or requests an unregistered neighboring path
- **THEN** no catalog SHALL be returned; ingress SHALL reject non-GET requests on the exact catalog path, and Axum SHALL reject unregistered paths and enforce existing authorization on protected routes

### Requirement: The initial catalog release is deployed and verified on Cloud

The Hibi backend SHALL be deployed on `calcifer-cloud` through the existing Hibi Flux Kustomization, pinned to the immutable `linux/amd64` manifest verified by the publication workflow. The rollout SHALL preserve the running database, issuer, backup, protected routes and Home-cluster configuration. Acceptance SHALL require a ready Flux reconciliation and Deployment on the promoted image and successful public HTTPS probes. This backend rollout SHALL NOT publish or install an Android APK.

#### Scenario: Production serves the promoted catalog after rollout
- **WHEN** Flux reconciles the activation commit and the Hibi Deployment becomes ready on the promoted image
- **THEN** unauthenticated HTTPS GETs for `it` and `en` SHALL return the published catalog bytes and matching language and validator headers
- **AND** a matching conditional GET for each locale SHALL return a bodyless `304`
- **AND** unauthenticated `/api/v1/spaces` SHALL remain protected, and `/healthz` and `/oauth2/callback`, including their descendant paths, SHALL remain unrouted publicly

### Requirement: Android updates translations without blocking foreground use

Android SHALL start from the newest usable same-language bundled or cached catalog. In builds configured with a Hibi API origin, it SHALL revalidate the selected language on launch and each subsequent foreground entry, and when the effective language changes, without blocking UI or sign-in. Catalog requests SHALL be sent only to that origin over HTTPS without Hibi credentials and SHALL coalesce overlapping checks. Android SHALL durably install and display a compatible newer catalog without restarting the activity, resetting drafts or navigation, or replaying an action. It SHALL NOT replace a usable copy with an older revision or with one for another locale or an unsupported format. A network failure, invalid response, or `304` SHALL leave the usable copy in place. A missing message in an otherwise valid catalog SHALL fall back to the bundled message for the same locale. The offline design variant SHALL NOT make catalog requests.

#### Scenario: New wording arrives during use
- **WHEN** Hibi foregrounds with a valid cached revision and receives a newer compatible revision for the same locale
- **THEN** it SHALL display the cached wording immediately, apply the new wording without resetting the current UI state, and reuse the new revision at the next launch

#### Scenario: A revalidation cannot advance the catalog
- **WHEN** a revalidation fails, returns `304`, returns invalid or incompatible data, or offers a revision lower than the usable local revision
- **THEN** Hibi SHALL keep the usable local wording without blocking the user or requiring sign-in

#### Scenario: The active download lacks a key known to this APK
- **WHEN** the app needs a message key missing from its otherwise usable downloaded catalog
- **THEN** Hibi SHALL display the bundled translation for that key in the selected language, not a raw key or an English placeholder on an Italian screen

#### Scenario: An APK update ships newer wording than the cache
- **WHEN** a user opens an updated APK offline with a bundled revision higher than the cached revision for the active locale
- **THEN** Hibi SHALL display the newer bundled wording

#### Scenario: The user switches language during a download
- **WHEN** a response for the former catalog locale arrives after Hibi has switched languages
- **THEN** the response SHALL NOT change the visible UI to the former language
