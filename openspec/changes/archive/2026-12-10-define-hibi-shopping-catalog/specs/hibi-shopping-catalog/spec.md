# Hibi shopping catalog

## Purpose

Define a portable shopping catalog contract that preserves product identity independently of reusable icons and makes localized product data available to future consumers.

## ADDED Requirements

### Requirement: The shopping catalog is a standalone versioned bundle

Hibi SHALL define a versioned shopping catalog independent of the Android app, the shared UI message catalogs, and the backend. The catalog SHALL contain product records and separate Italian and English product locale files. Local SVG assets SHALL be optional when no product references them; a bundle with no icon files or icon directory SHALL be valid if it otherwise meets the contract. The format and standalone validation command SHALL be documented for both manually authored and future generated bundles.

#### Scenario: Check a catalog without running Hibi

- **WHEN** a contributor validates a complete catalog of a supported version on its own
- **THEN** validation SHALL succeed without Android tooling, a running Hibi service, or network access.

### Requirement: Multiple catalog products can share one icon without sharing identity

Each product SHALL have a stable, unique ID and SHALL support an optional reference to a catalog SVG. Multiple products SHALL be able to reference the same SVG without inheriting names, aliases, or quantity presets from each other or from that SVG. SVGs SHALL be independent of product metadata.

#### Scenario: Two reference products use the same drawing

- **WHEN** the checked-in catalog contains Pane and Pane integrale
- **THEN** they SHALL have different product IDs and reference the same bread SVG.

#### Scenario: An icon is omitted

- **WHEN** a product omits the optional icon reference and the rest of the bundle is valid
- **THEN** validation SHALL accept the bundle.

#### Scenario: An icon reference is invalid

- **WHEN** a product supplies an icon reference with no matching catalog SVG
- **THEN** validation SHALL reject the bundle.

### Requirement: The catalog stores localized product names and aliases by product ID

Each product SHALL have a nonblank name in both Italian and English. A product locale entry SHALL support an optional list of aliases in that language. Locale entries SHALL reference existing product IDs, not icon IDs.

#### Scenario: Shared icons do not collapse translated product names

- **WHEN** the locale entries for the two reference products are read in Italian and English
- **THEN** their names SHALL be `Pane` and `Pane integrale` in Italian and `Bread` and `Wholegrain bread` in English, with each name associated with its own product ID.

### Requirement: The catalog represents quantity presets independently of localized labels

A product SHALL support an optional ordered list of quick quantities. Each entry SHALL pair a finite positive numeric amount with a supported unit identifier, without requiring localized display text. An absent preset list SHALL represent no quick quantities.

#### Scenario: Pane exposes ordered quick quantities

- **WHEN** a consumer reads the reference Pane product
- **THEN** its quick quantities SHALL represent one piece, two pieces, and 500 grams in that order.

### Requirement: The catalog validator reports contract errors

Standalone validation SHALL reject malformed data, unsupported schema versions, duplicate product IDs, missing or orphaned translations, invalid SVG references, and invalid quantity presets. Failures SHALL identify the relevant location and return a failing exit status. The same validator SHALL be usable on the checked-in catalog and on an alternate bundle directory.

#### Scenario: A candidate bundle contains inconsistent data

- **WHEN** validation is run on a candidate bundle with an unknown product in a locale file, a missing required product name, or a preset with an unsupported unit
- **THEN** validation SHALL fail and report the affected file and entry or field.
