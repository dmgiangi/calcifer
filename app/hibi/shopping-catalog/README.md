# Hibi shopping catalog v1

A hand-authored or generated bundle has the same layout. Paths are relative to
its root and are case sensitive. Only the following paths are publishable:

| Path | Content |
| --- | --- |
| `products.json` | Required UTF-8 JSON object with integer `schemaVersion: 1` and a `products` array. |
| `locales/it.json`, `locales/en.json` | Required UTF-8 JSON objects keyed by product ID. |
| `icons/<iconId>.svg` | Optional reusable outline SVG. The file's basename without `.svg` is the icon ID. |

- A product requires a unique `id`. `iconId` is optional; if supplied, it must
  resolve to an SVG in this bundle. Product and icon IDs use lowercase ASCII
  kebab-case (`[a-z][a-z0-9]*(?:-[a-z0-9]+)*`). More than one product can share
  an icon. If no product references an icon, `icons/` can be omitted entirely.
- `quickQuantities` is an optional ordered array. Each entry requires only
  `amount` and `unit`. Units are `piece` and `gram`. Amounts are unquoted,
  positive JSON numbers at most `999999.999`, with up to three fractional
  digits as written (including trailing zeros) and no exponent notation.
  For example, `0.500` is valid; `0.5000`, `5e-1`, `"0.5"`, and `0` are not.
- Each locale must cover exactly the product IDs. A locale entry requires a
  nonblank `name` and may supply an `aliases` array of nonblank strings, in
  that language. Names, aliases and presets belong to products, not icons.
- Optional fields are omitted, not `null`; absent lists mean empty lists.
  JSON objects must not contain duplicate keys or fields beyond the ones listed.
- An SVG has one root in the SVG namespace (`http://www.w3.org/2000/svg`), a
  finite four-number `viewBox` with positive width and height, `fill="none"`,
  and `stroke="currentColor"`. Optional root attributes are `stroke-width`,
  `stroke-linecap`, and `stroke-linejoin`. Use one or more direct `path`
  children with only `d` and optionally one direct, text-only `title`. No
  external references, styling, scripts, DTDs, processing instructions,
  comments, or embedded product metadata.

The Pane and Pane integrale examples use the product and locale data from
[`x-catalog-examples`](../contracts/openapi.yaml). The canonical `bread-loaf.svg`
contains only the outline from the [historical artwork](../../../docs/hibi-shopping-mockups/pane.svg),
not its title or metadata. The synthetic OpenAPI SVG and manifest digests
are wire fixtures, not a manifest for this source module.

## Offline validation

From the repository root, run `python3 app/hibi/shopping-catalog/validate.py`
for this bundle, or append a bundle directory to validate another bundle.
The default directory is relative to the script, not the working directory.
The validator uses only the Python 3 standard library. It exits `0` for a
valid bundle and nonzero for an invalid one, reporting the affected file and
location on standard error. It does not modify the candidate or publish it.

Run the module tests with
`python3 -m unittest discover -s app/hibi/shopping-catalog -v`.

## Releasing a catalog update

The backend image ships the catalog; the Android APK does not need to be rebuilt.
For a content update, copy the exact payload files of the current revision to
`history/<revision>/`, edit the current payload, and increase `revision.txt`.
Keep all prior snapshots unchanged, even when rolling back to older content.
Neither `revision.txt` nor `history/` changes the v1 bundle format sent to phones.
The [backend release runbook](../backend/OPERATIONS.md#shopping-catalog-release-candidate-not-approved-for-activation)
explains how the workflow compares against the last published image.
