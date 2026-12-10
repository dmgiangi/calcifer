# Hibi shopping catalog contracts

## Purpose

Define the shared v1 bundle and the behavior of catalog delivery and Shopping audit. `app/hibi/contracts/openapi.yaml` is authoritative for HTTP operations, statuses, headers and message schemas.

## ADDED Requirements

### Requirement: The v1 source bundle has one validation contract

The bundle SHALL contain UTF-8 `products.json` with `schemaVersion: 1` and a `products` array, `locales/it.json` and `locales/en.json` keyed by product ID, and optional `icons/<iconId>.svg` files. These are the only publishable paths. Each product SHALL have a unique `id` and MAY have `iconId` and an ordered `quickQuantities` array. Product and icon IDs SHALL match lowercase ASCII kebab-case (`[a-z][a-z0-9]*(?:-[a-z0-9]+)*`). Every supplied icon reference SHALL resolve. Each locale SHALL cover exactly the product IDs and provide a nonblank `name` and optional `aliases` array of nonblank strings. Optional fields SHALL be omitted, not null; absent lists SHALL read as empty. JSON SHALL reject duplicate keys and unknown fields in the defined objects. Local tooling and the publisher SHALL enforce the same acceptance rules. The standalone validator interface SHALL be `python3 app/hibi/shopping-catalog/validate.py [bundle-directory]`, defaulting to the checked-in bundle, exiting zero for a valid bundle and nonzero with a location for invalid input.

#### Scenario: A publisher validates a locally valid bundle
- **WHEN** the same v1 bundle directory is passed to the standalone validator and the publisher's format validation
- **THEN** both SHALL reach the same format-validation result without relying on Android tooling.

#### Scenario: A bundle contains no icons
- **WHEN** a valid bundle has no icon references and no `icons/` directory
- **THEN** both the validator and publisher SHALL accept it, and the publication SHALL include only the product file and the two locale files.

### Requirement: Catalog presets and SVGs are portable data

Each quick quantity SHALL be an object with `amount` and `unit`. V1 units SHALL be `piece` and `gram`. Amounts SHALL be positive exact JSON decimals without exponent notation, with at most three fractional digits and a maximum of `999999.999`; comparisons SHALL NOT depend on floating-point rounding. SVG icons SHALL be self-contained outline graphics: one SVG root in the SVG namespace with a finite `viewBox` of positive width and height, `fill="none"` and `stroke="currentColor"`; at least one path with `d`; and optionally a text-only `title`. V1 SHALL allow only root presentation attributes `stroke-width`, `stroke-linecap`, and `stroke-linejoin` in addition to those required, and no other path attributes. External references, scripts, styling, DTDs, and embedded product metadata SHALL be rejected.

#### Scenario: Two products use a recolorable icon with different presets
- **WHEN** `bread` and `wholegrain-bread` reference the same valid `bread-loaf.svg`
- **THEN** the shared SVG SHALL carry no product-specific data and each product's presets SHALL be interpreted independently in array order.

### Requirement: A manifest identifies an immutable publication of the source bundle

A publication revision SHALL be globally unique and strictly increasing across catalog formats, independent of the format version. Its association with the published manifest and files SHALL never change, including after recovery from an older backup. The manifest SHALL identify each published bundle path exactly once, and each file's digest SHALL be computed over its original bytes. A lookup by digest SHALL return exactly the registered bytes. The manifest ETag SHALL identify exactly the returned representation. An APK snapshot used for verifiable provenance SHALL use a manifest and matching bytes from a published revision; Android SHALL NOT mint revisions.

#### Scenario: A new product reuses an unchanged icon
- **WHEN** a new publication changes the locale and product files but not `icons/bread-loaf.svg`
- **THEN** the manifest SHALL carry a new revision and the same digest for the unchanged SVG.

### Requirement: Shopping writes report optional context without changing confirmed text

The optional catalog context in a create-item request SHALL describe the revision used by the draft and the final input, not a later background update. Absent or malformed context SHALL NOT prevent an otherwise valid Shopping request from saving or alter its confirmed text. When context is a JSON object, the backend SHALL independently retain a well-formed reported revision even if another field is invalid or the revision is unknown. It SHALL also capture the latest published revision for a well-formed and supported reported format at save time, if one exists, independently of whether the reported revision is valid or known. An absent or non-object context supplies neither value. A context that fails the client schema SHALL NOT be used to verify selection, input origin or availability; retain the two revision values only when their independent rules allow it. A schema-valid context SHALL keep reported input origin separate from verified availability.

#### Scenario: A legacy application saves an item
- **WHEN** a client sends a valid create request without catalog context
- **THEN** the item SHALL be saved with its confirmed text, no reported or server revision SHALL be recorded, and unverifiable context SHALL remain unknown.

#### Scenario: Another field is malformed in an object reporting a valid revision
- **WHEN** a valid create request reports a well-formed revision and supported format but supplies an invalid locale
- **THEN** the item SHALL be saved, the reported and available server revisions SHALL be recorded, and neither revision SHALL be used to infer product or quantity availability from that context.

### Requirement: Catalog comparisons distinguish gaps from unknown results

For each captured revision, product and quick-quantity availability SHALL be compared separately and recorded as `present`, `absent`, `unknown`, or `not_applicable`. Manual product text SHALL match exactly against the locale's name or aliases after NFC normalization, trimming and collapsing whitespace, and locale-independent Unicode lowercasing. Only a unique match SHALL resolve a product. If the draft resolves an ID, the server revision SHALL be checked for that ID. Only when manual text definitively has no match in a known draft revision SHALL it be evaluated against the server revision's locale. An unknown draft revision, a draft revision belonging to a different format, an ambiguous draft match, or an inconsistent claimed selection SHALL NOT be reinterpreted as a different product against the server revision. A claimed selection SHALL be verified against the known draft revision and its normalized confirmed name or alias. Quantity availability SHALL compare only the canonical amount/unit for a resolved product against its presets. Empty quantities or an absent product SHALL yield `not_applicable` for quantity; otherwise, malformed context, an unavailable revision, ambiguous match, inconsistent selection, or unparseable quantity SHALL yield `unknown` where no comparison is possible. The v1 text parser SHALL accept a single unsigned decimal amount written with ASCII digits and `g`, Italian `pezzo`/`pezzi`, or English `piece`/`pieces` in the declared locale. The amount SHALL be positive, at most `999999.999`, and have at most three fractional digits as written, including trailing zeros. The parser SHALL accept a decimal point in both locales and also a decimal comma in Italian; it SHALL NOT infer units or parse signs, exponent notation, grouping separators, unsupported units, or compound quantities. A manually typed quantity that matches a preset SHALL be recorded as `present`, independently of its source. Outcomes SHALL be preserved as of insertion, not recomputed on later publication.

#### Scenario: A later publication adds a missing product
- **WHEN** `Banane` has no exact match in the known draft revision but resolves uniquely in the newer server revision for Italian
- **THEN** its product comparisons SHALL be `absent` and `present` respectively, without replacing the saved name.

#### Scenario: An alias is reassigned
- **WHEN** a manual input uniquely resolves to one product in the draft revision and the same alias names a different product in the server revision
- **THEN** server-side availability SHALL be evaluated for the draft product's ID, not the new owner of the alias.

#### Scenario: A client reports an unknown revision
- **WHEN** a valid shopping write reports a well-formed revision the server cannot resolve
- **THEN** the backend SHALL preserve the reported revision and the latest compatible server revision when available, save the confirmed item text, and record product availability as `unknown` on both sides even if the text would match in the server revision. Quantity availability SHALL remain `unknown` for a nonempty quantity and `not_applicable` for an empty quantity.

#### Scenario: A person types a quantity that also exists as a preset
- **WHEN** a client reports manual quantity entry of `500 g` for an unambiguously resolved product with the matching preset in a known revision
- **THEN** quantity availability for that revision SHALL be `present`, while `quantitySource` is recorded as `manual` and the confirmed quantity remains `500 g`.

#### Scenario: A typed quantity is outside the v1 comparison grammar
- **WHEN** an item resolves to a known product and the confirmed quantity is `+1 g`, `0 g`, or `0.5000 g`
- **THEN** the item SHALL be saved with that text and quantity availability SHALL be `unknown` for that revision.
