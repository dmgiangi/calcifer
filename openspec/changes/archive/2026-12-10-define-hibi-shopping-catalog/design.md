# Design

## Context

Hibi currently stores an item as a name with optional quantity and note text. Separately, Hibi has Italian and English UI message catalogs that are packaged in Android and can be updated by the server. Neither contract needs to change to define the new shopping catalog. See [proposal.md](proposal.md) for scope.

## Goals / Non-Goals

**Goals:** Make the same catalog format usable by hand-authored data, a future generator, and a future frontend. Verify the complete bundle locally without building Android or running a service.

**Non-Goals:** Implementing the generator, packaging or loading the catalog in the APK, choosing an Android SVG renderer, defining search ranking or matching, or changing cart persistence.

## Decisions

### Keep the shopping catalog independent and version the bundle

Use `app/hibi/shopping-catalog/` as the canonical source, not an Android or backend module. Implement the versioned layout from the `hibi-shopping-catalog-contracts` specification; the table below summarizes the v1 module. A generator can write the same layout without depending on the application. The backend publishes it independently of the APK and the existing UI messages; a later Android build can package a snapshot of a published revision.

| Path relative to the module | Version 1 contract |
| --- | --- |
| `products.json` | An object with `schemaVersion` and a `products` array. Each entry has a stable `id`, an optional `iconId`, and optional ordered `quickQuantities` entries containing numeric `amount` and `unit`. An absent preset list is equivalent to an empty list. |
| `icons/<iconId>.svg` | A self-contained graphic. The basename supplies the icon ID. The sample icon has no background fill and uses `currentColor` for the stroke. The SVG does not carry product data. |
| `locales/it.json`, `locales/en.json` | UTF-8 objects keyed by product ID, each mapping to an entry with a nonblank `name` and optional `aliases` array of nonblank strings in that language. An absent alias list is equivalent to an empty list. |

### Keep product identity, appearance, and wording separate

Use stable lowercase ASCII identifiers with kebab-case words. Give `bread` and `wholegrain-bread` separate records, both referencing `bread-loaf`. Reusing an SVG must not conflate names or imply shared presets. Aliases belong to a translated product entry, not to an icon. The reference data represents Pane integrale as a product, not as an alias of Pane. Do not maintain a second copy of the product names in the shared UI message catalogs or on the SVG itself.

### Define presets as ordered data, not display text

Use the v1 decimal and unit rules in `hibi-shopping-catalog-contracts`. Preserve array order. The documented Pane example uses one piece, two pieces, and 500 grams in that order. The future frontend can format these labels in the active language; the catalog does not require the user to choose one or restrict free-form quantities. Do not introduce a quantity-profile layer until there is a real need to share presets independently of icons.

### Validate the bundle as a whole

Provide a local validator and tests with no external package requirement. Validate the checked-in catalog and accept another directory as input so future generator output can be checked by the same command. Check format version, ID uniqueness, locale coverage in both directions, optional icon references, and preset values. An omitted icon reference is valid; a reference to a missing icon is not. Reject malformed data with an actionable file and record or field location and a failing exit status. File-by-file syntax checks would miss broken references across products, locale files, and SVGs.

## Risks / Trade-offs

- **Users keep an APK snapshot until their client supports catalog updates** → Keep the bundle small and independent of the updater and apply the same validation contract to both published and bundled data.
- **A shared drawing could obscure distinct variants** → Verify that the reference catalog retains separate product IDs and translations even though both records use the same SVG.
- **Mockups could be mistaken for acceptance criteria** → Preserve them as historical design references. They illustrate the future flow and icon treatment, not the exact products, search results, or runtime behavior of the v1 data module.

## Mockups (reference only)

![Reviewed shopping flow: product search, quantity selection, and free-text fallback](mockups/panoramica.png)

![Reviewed outline-only product and free-text icons on the tile background](mockups/dettaglio-icone.png)

![Saved-item variants: original text, original text with icon, and localized name with icon and original text](mockups/articolo-salvato-varianti.png)

![Suggestion variants: only typed text, typed text before a similar product, and an exact catalog match](mockups/suggerimenti-varianti.png)

The saved-item presentation and the ordering of suggestions are open frontend decisions. The mockups neither change the cart response contract nor turn the backend's audit comparison into a UI search rule.

## Migration Plan

None. No application consumes the catalog in this change, so there is no existing data to migrate or service to release.
