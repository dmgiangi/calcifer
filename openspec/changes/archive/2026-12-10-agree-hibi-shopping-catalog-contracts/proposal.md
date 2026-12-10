# Agree the Hibi shopping catalog contracts

## Why

The standalone catalog module and the backend should be implementable in parallel without inventing incompatible bundle, publication, or shopping audit formats.

## What Changes

- After `add-hibi-openapi-contracts` establishes the tested Shopping HTTP baseline, extend `app/hibi/contracts/` with catalog manifest and asset operations and the optional `catalogContext` request field, with shared wire examples.
- Define the v1 source bundle, offline validator and audit behavior in OpenSpec. The shared OpenAPI document is authoritative for the HTTP representation; OpenSpec describes the behavior beyond the wire format.
- Record which development change owns each implementation and what the integration change will verify.

## Capabilities

### New Capabilities

- `hibi-shopping-catalog-contracts`: Shared v1 data and wire format for the catalog and its use in shopping writes.

### Modified Capabilities

None.

## Impact

OpenSpec and shared OpenAPI artifacts with synthetic wire examples only; no application runtime code, bundle validator, infrastructure, or deploy. The verified HTTP baseline is a prerequisite. Approve this extension before the two catalog development changes start; it does not require either catalog implementation or their integration to exist.
