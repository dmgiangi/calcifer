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

Run the standalone validator tests with
`python3 -m unittest discover -s app/hibi/shopping-catalog -p test_validate.py -v`.

## Generating products

Install Python 3.11+, uv, and the system Cairo shared library. From this
directory run `uv sync --locked` and `uv run --locked python -m unittest
discover -v`. The initial input is `product-list.txt` and `processing.csv`
starts with Carrots. Add one name per line to the input and commit it on a
dedicated branch before running. CSV state is maintained by the generator;
product keys cannot collide with existing IDs. Names are curated manually,
and the generator does not detect synonymous products.

Set `SHOPPING_CATALOG_OPENROUTER_APY_KEY` in the process environment without
placing its value in Git. From a clean worktree on a dedicated branch run
`uv run --locked shopping-catalog`. Use `--svg-model`, `--svg-effort`,
`--vision-model`, `--review-model`, `--metadata-model`, or `--attempts` to override the defaults.
The SVG generator uses GPT-6.2 Sol with the editorial prompt, high reasoning
effort, a 3072-token limit, and the endpoint's default temperature. GPT-6.1 Terra
identifies the image without a label. GPT-6.2 Sol with low reasoning effort then
reviews the image with the label and the blind observation. GPT-6.1 Terra
generates metadata for approved icons. OpenRouter charges depend on prompts,
model prices and retries. Inspect the first Carrots result before
adding the remaining input. A complete product and its CSV state are committed
together; the command never pushes. The process uses a repository-wide lock.

The editorial prompt asks for a rounded 1.3-unit stroke in a 24-unit viewBox.
It allows groups of two or three items when a familiar arrangement helps
identify the product. The supplied product name is the only variable.

Each attempt saves local diagnostic artifacts under `.artifacts/<product-id>/`:
the generated SVG, rendered PNG, and raw recognition, review, and metadata responses when
available, model IDs, and outcome. Files from failed attempts are retained too;
they are ignored by Git and can be removed when no longer needed. Credentials
are excluded and redacted from saved text. These files are local diagnostics,
not part of the published catalog.

The recognition decision accepts a direct match or a familiar retail form with
a stated visual cue. An incompatible icon can be regenerated within the attempt
limit. An uncertain icon is reported for human review and remains pending.

If the process stops with a dirty worktree, inspect `git status` and the diff,
then explicitly finish or revert only the changes you own before retrying.
Do not blindly reset a worktree containing other people's changes. Failed model
attempts are reported and retried on the next run. Do not publish the catalog
until the revision and release process below has been completed.

## Releasing a catalog update

The backend image ships the catalog; the Android APK does not need to be rebuilt.
For a content update, copy the exact payload files of the current revision to
`history/<revision>/`, edit the current payload, and increase `revision.txt`.
Keep all prior snapshots unchanged, even when rolling back to older content.
Neither `revision.txt` nor `history/` changes the v1 bundle format sent to phones.
The [backend release runbook](../backend/OPERATIONS.md#shopping-catalog-release)
explains how the workflow compares against the last published image.
