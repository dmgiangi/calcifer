# Proposal

## Why

Hibi publishes a bilingual product catalog with icons and quantity presets. Android Shopping can use these data to speed up adding items and help members recognize the same product in a shared cart across languages.

## What Changes

- Follow the Shopping mockups with a two-step add-item flow. Search localized names and aliases, select a catalog product or keep the typed name, then confirm an optional quantity and note. Show up to six presets in two rows of three.
- Load a verified published catalog on first launch and refresh it by manifest and object digest. Keep a usable snapshot through failed refreshes and hold a consistent revision and locale for each open draft.
- Send the draft provenance through the existing `catalogContext` create contract. Include an optional verified `catalogProductId` in the item response and subsequent cart reads using the resolved ID already stored by the backend.
- Show a catalog icon and localized name for a verified selection in the shared cart. Keep the confirmed name as supporting text when it differs and as the primary text when no usable catalog association exists. Preserve quantity and note as entered.
- Verify both languages with a disposable backend and Android fixture. Release the compatible backend and then verify the signed Android upgrade and Shopping flow on the Samsung Galaxy A54.

## Capabilities

### New Capabilities

- `hibi-android-shopping-catalog` covers catalog retrieval, the add-item flow and product presentation in shared carts.

### Modified Capabilities

- `hibi-shared-shopping` exposes the optional verified catalog association in item responses to authorized space members.

## Impact

Changes affect the Android Shopping flow and localized UI messages, the shared Shopping OpenAPI contract and fixtures, Rust Shopping response serialization, and the backend and Android release checks. The current PostgreSQL schema already holds the required data. Existing items and clients continue to work with confirmed text. The release keeps the published Shopping catalog and its history intact.

## Non-goals

Catalog generation, expanding the product list, editing existing cart items, a database reset, and changes to other sections or clusters are outside this scope.
