# Add shared Hibi OpenAPI contracts

## Why

Hibi's Android client and Rust backend currently test Shopping separately with independently maintained HTTP expectations. Establish a machine-readable contract for the existing API before adding catalog delivery and provenance.

## What Changes

- Add a neutral OpenAPI package at `app/hibi/contracts/`, with shared, synthetic Shopping examples.
- Check actual Rust router responses and Android request serialization and response decoding against the same contract in their existing test suites.
- Document only current cart and item operations. Keep their wire behavior unchanged and defer catalog endpoints and `catalogContext` to `agree-hibi-shopping-catalog-contracts`.

## Capabilities

### New Capabilities

- `hibi-http-contracts`: A shared machine-readable Hibi HTTP baseline and provider and consumer conformance checks, initially for existing Shopping operations.

### Modified Capabilities

None. Existing Shopping behavior and authorization do not change.

## Impact

Adds contract artifacts and test wiring for Hibi Rust and Android. No new product endpoints, runtime dependencies, generated clients, schema migrations, APK release, or Cloud deployment. The catalog contracts change extends this baseline once it is verified.
