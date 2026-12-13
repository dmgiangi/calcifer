# hibi-android-shopping-catalog Specification

## Purpose
Let Android users choose products and quantities from the published Hibi catalog and recognize selected products in a shared cart in either supported language.

## Requirements

### Requirement: Android uses a complete verified Shopping catalog snapshot

Android SHALL use a verified published v1 snapshot from its APK or local cache. It SHALL revalidate the manifest over HTTPS from the configured Hibi origin with its ETag and reuse verified objects by digest. It SHALL activate a newer snapshot only after its complete manifest and referenced data pass validation. Refresh failures SHALL preserve the previous usable snapshot and manual entry SHALL remain available.

#### Scenario: An updated publication reuses an icon
- **WHEN** a newer manifest changes product or locale bytes and retains an icon digest already verified by Android
- **THEN** Android SHALL reuse that icon, verify the changed objects and activate the complete publication as one revision

#### Scenario: The manifest is unchanged
- **WHEN** revalidation returns a bodyless `304`
- **THEN** Android SHALL keep its active snapshot without fetching catalog objects again

#### Scenario: A refresh is interrupted or invalid
- **WHEN** a download stops partway or returns an object that fails digest or content validation
- **THEN** Android SHALL continue to use its previous verified revision and allow a later refresh to retry

### Requirement: Add item searches localized catalog products and supports manual names

Android SHALL offer a two-step add-item flow in the selected cart. The first step SHALL search names and aliases in the app language as the person types. Exact matches SHALL precede partial matches. Without an exact match, the manual text action SHALL appear before any partial results. The person SHALL be able to keep the typed text. Distinct products SHALL remain distinct even when they share an icon. The suggestions SHALL use a vertically scrollable grid of three columns with a viewport sized for up to two full rows. Each tile SHALL use a tonal surface from the active theme and center its outline icon in a slot up to 52 dp, with no separate icon background. The manual choice SHALL have the same tile dimensions as catalog choices and show a decorative question mark above its descriptive label. The dialog SHALL use the step titles without displaying a numeric step counter. Suggestion labels SHALL stay on one line and shrink to fit down to a readable minimum, with ellipsis only when the label still does not fit. The full label SHALL remain accessible. The dialog SHALL omit the standalone Refresh button on both steps and retain pull-to-refresh, its accessibility action, and retry after an error.

#### Scenario: Products share an icon
- **WHEN** `Pane` and `Pane integrale` match a query and share one icon
- **THEN** Android SHALL offer two product choices with their own names, IDs and presets

#### Scenario: The typed name has no exact match
- **WHEN** the person searches for a nonblank item without an exact match
- **THEN** Android SHALL offer the exact typed name first and allow the person to proceed with a manual item

#### Scenario: More than six name choices are available
- **WHEN** the search produces more than two rows of choices
- **THEN** the first six choices SHALL be visible in the grid and the remaining choices SHALL be reachable by scrolling within it

### Requirement: The quantity step records the final input for the pinned draft

The second step SHALL show the chosen product or manual name and retain optional quantity and note fields. A catalog selection SHALL display up to the first six presets in catalog order, arranged in at most two rows of three. Android SHALL localize the preset labels. A draft SHALL keep the revision and effective locale captured when opened. For a draft using a verified snapshot, Android SHALL submit that revision, locale and final input sources through `catalogContext`. It SHALL report a product ID only for a catalog choice. It SHALL report a quantity as `preset` only when the final value comes from a selected preset, `manual` after text entry or editing, and `none` when empty. Without a verified snapshot, Android SHALL allow the existing manual write without catalog context.

#### Scenario: Six presets are available
- **WHEN** a selected product offers six or more valid presets
- **THEN** Android SHALL show the first six in two rows of three and still allow an empty or manually entered quantity

#### Scenario: A quantity is typed instead of chosen
- **WHEN** a person types the same quantity that is available as a preset
- **THEN** Android SHALL send the confirmed text and report `manual` as the quantity source

#### Scenario: The catalog refreshes during a draft
- **WHEN** a newer snapshot activates while the add-item dialog is open
- **THEN** the draft SHALL keep its original revision, locale, selected product and entered text through confirmation or retry

### Requirement: Shared carts localize a verified selection for the viewer

Android SHALL display the viewing locale's product name and any available icon when the response contains an ID that resolves in the active verified snapshot. It SHALL show the confirmed name as supporting text when it differs from the displayed name. Rows without a usable association SHALL display the confirmed text. The quantity and note SHALL remain the original saved values in all cases.

#### Scenario: A shared selection is read in another language
- **WHEN** one member adds the catalog product `Pane integrale` in Italian and another opens the same cart in English with that product in their snapshot
- **THEN** the other member SHALL see `Wholegrain bread` and its available icon, with `Pane integrale` beneath it and the saved quantity and note intact

#### Scenario: A saved item has no usable association
- **WHEN** an item was typed manually or its verified ID cannot be resolved in the viewer's snapshot
- **THEN** the viewer SHALL see the saved name, quantity and note using the regular text row
