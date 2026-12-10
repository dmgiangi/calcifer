# Hibi HTTP contracts

## Purpose

Maintain one machine-readable baseline for the HTTP interface used by the Hibi backend and Android client and verify that both conform to it.

## ADDED Requirements

### Requirement: The Shopping HTTP baseline is shared and machine-readable

Hibi SHALL maintain an OpenAPI document and synthetic, schema-validated request and response examples in `app/hibi/contracts/`, independent of the Android and backend projects. The initial baseline SHALL describe the existing list-carts, create-cart, create-item, delete-item and delete-cart operations, including their paths, request fields, response statuses and body shapes, without changing their behavior. The package SHALL NOT be a production runtime dependency.

#### Scenario: An example does not match its documented operation
- **WHEN** a shared example is incompatible with the OpenAPI request or response for its operation and status
- **THEN** contract verification SHALL fail.

### Requirement: The backend and Android verify the shared HTTP baseline

Backend verification SHALL use the shared contract and examples to check actual Shopping router responses, including status, media type when present, and body shape or absence. Android verification SHALL check requests produced by the actual client against the relevant OpenAPI operation and SHALL decode representative shared responses through the actual client parser without a running backend. Both SHALL use the examples from the same package rather than maintaining copies of their wire expectations. The verification procedure SHALL document how to run the contract checks and both application suites.

#### Scenario: A backend response no longer conforms
- **WHEN** the router emits a response that is missing a contract-required field or emits a body for a documented bodyless response
- **THEN** backend contract verification SHALL fail.

#### Scenario: Android breaks compatibility with a documented response
- **WHEN** the Android client cannot decode a shared, contract-valid Shopping response into the expected client data
- **THEN** Android contract verification SHALL fail without contacting a deployed backend.
