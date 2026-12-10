# Define the Hibi shopping catalog

## Why

Hibi needs a stable data contract for product suggestions before the Android flow or a catalog generator is built. Products such as Pane and Pane integrale must remain distinct even when they share one icon.

## What Changes

- Implement the standalone v1 bundle and validator from `agree-hibi-shopping-catalog-contracts` under `app/hibi/shopping-catalog/`, for product records, reusable SVGs, localized names and aliases, and ordered quantity presets.
- Provide a small Italian/English catalog with Pane and Pane integrale sharing one SVG, plus local validation of the format and references.
- Include the [shopping flow](mockups/panoramica.png), [outline-icon detail](mockups/dettaglio-icone.png), [saved-item variants](mockups/articolo-salvato-varianti.png), and [suggestion variants](mockups/suggerimenti-varianti.png) as references for a later frontend change, not UI requirements of this change.

## Capabilities

### New Capabilities

- `hibi-shopping-catalog`: Defines the versioned, independently validated catalog contract and its reference data.

### Modified Capabilities

None.

## Impact

Starts after contract approval, in parallel with backend development. Hands off a validated reference bundle and standalone validator to `align-hibi-shopping-catalog-integration`. Does not change Android code or APK packaging, the existing UI translation catalogs, the shopping API or database, or cluster configuration. Catalog generation and Android consumption are follow-up work.
