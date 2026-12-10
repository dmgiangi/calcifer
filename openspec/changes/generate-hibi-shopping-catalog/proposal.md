# Proposal

## Why

The shopping catalog currently contains only manually authored examples. Building a larger, consistent catalog needs a repeatable workflow that can stop and resume without losing completed products.

## What Changes

- Add a uv-managed Python catalog generator using a manually maintained product list, CSV processing state initialized with `Carrots` as the first pending test product, and configurable OpenRouter models for SVG generation, visual recognition and metadata including Italian and English translations; read its API key from `SHOPPING_CATALOG_OPENROUTER_APY_KEY`.
- Process one product at a time under a singleton lock in a clean Git worktree on a dedicated branch; validate the updated bundle and commit each completed product together with its CSV state.
- Release one catalog revision from the products committed at the agreed stopping point. Preserve published history and keep the remaining names eligible for a later run. Use the existing backend release and Cloud activation gates.
- After backend release, review the Android frontend against the released catalog and record findings and any needed follow-up.

## Capabilities

### New Capabilities

- `hibi-shopping-catalog-generation`: Generate, verify, checkpoint and resume catalog products from a manually maintained list.

### Modified Capabilities

None. Existing catalog and publication contracts remain in force.

## Impact

The catalog module gains Python tooling, uv dependencies, a product list and CSV state; OpenRouter access requires an external credential. The generated bundle affects backend packaging and the calcifer-cloud release, subject to the existing release change and its gates. Android is reviewed last; frontend release or implementation beyond that review is not assumed. No calcifer-home configuration changes are intended.
