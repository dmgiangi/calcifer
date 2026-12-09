# Proposal

## Why

Hibi's Android UI is currently English-only, with most text embedded in Kotlin. Starting with Italian and English should make the existing app usable in either language, including on a first launch offline, while allowing wording fixes to reach installed apps without a new APK.

## What Changes

- Support Italian and English in Hibi's native UI, including sign-in, spaces, shopping, dialogs, validation, errors, plurals, and accessibility labels. Use Android's language preferences; do not add an account-level preference or an in-app language picker.
- Keep a single source catalog in `app/hibi/localization/`, with a shared publication revision for both languages and a separate format version. Use it for both the bundled Android snapshot and the public backend response.
- Revalidate the active language's catalog in the background when the configured app opens or returns to the foreground. Prefer the newest valid local copy immediately, then apply a newer validated response without an APK update or an app restart.
- Keep the widget and Android-managed labels on local Android resources. Preserve user-authored data, backend error codes, and the externally hosted browser sign-in experience.
- Publish wording changes through the Hibi backend release workflow. For the initial rollout, publish the tested image, promote its immutable digest through the existing Hibi Flux Kustomization on `calcifer-cloud`, and verify the public catalog on production HTTPS. Expose only the exact catalog GET; do not add a new service, database, publishing UI, Gradle module, or Home-cluster route. Android APK publication is a separate rollout.

## Capabilities

### New Capabilities

- `hibi-android-localization`: Native Italian and English UI, a bundled fallback, and foreground updates from a revisioned public catalog.

### Modified Capabilities

- `android-hello-world-widget`: Localize the widget's existing greeting with packaged Android resources while preserving offline operation and tap-to-open behavior.

## Impact

- `app/hibi/android/`: Compose screens and presentation state, Android locale configuration and resources, foreground lifecycle, catalog cache, and Gradle verification.
- `app/hibi/localization/` and `app/hibi/backend/`: Shared catalog data and validation, Rust packaging, a public HTTP route, and publication and rollback documentation.
- `calcifer-cloud`: Exact-path Hibi ingress allowlist for catalog downloads. No change to protected API access, issuer configuration, signing, or admission policy.
