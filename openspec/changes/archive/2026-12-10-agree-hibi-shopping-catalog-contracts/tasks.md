# Tasks

## 0. Extend the verified HTTP baseline

- [x] 0.1 After `add-hibi-openapi-contracts` is complete, extend `app/hibi/contracts/openapi.yaml` and the shared wire examples. Use the agreed v1 wire details below as authoring inputs, not as a second schema. Validate OpenAPI and its examples with the baseline tooling; preserve existing Shopping request and response compatibility.

  - Document `GET /api/v1/shopping/catalog/manifest?schemaVersion=1` with UTF-8 JSON fields `schemaVersion`, `revision` (integer `1..9007199254740991`), and `files` entries with bundle-relative `path` and `sha256` (64 lowercase hex characters). Include ETag, conditional requests and bodyless `304`, `400` for invalid or ambiguous selectors and `404` for a well-formed format with no available publication.
  - Document `GET /api/v1/shopping/catalog/files/{sha256}` with the same digest encoding, the immutable file response and the response for an unpublished digest. Keep both catalog routes unauthenticated and GET-only.
  - Document optional create-item `catalogContext` with `schemaVersion`, `revision` (same revision schema), `locale` (`it`, `en`), `productSource` (`catalog`, `manual`), `productId` required for catalog selections and omitted for manual entries (using the bundle's product ID format), and `quantitySource` (`preset`, `manual`, `none`). Include examples for legacy requests and well-formed context. The backend's tolerance of malformed context is a separate behavior test, not a client example.

## 1. Review the contracts

- [x] 1.1 Review and approve the v1 bundle layout, standalone validator interface, SVG rules, exact quantity encoding, and publication manifest with both development perspectives represented in the delegated review; verify both can prepare fixtures from the same specification.
- [x] 1.2 Review and approve the shopping request context and per-revision comparison rules using the audit decision table in `design.md`. Verify that it distinguishes legacy and malformed context, unknown revisions, alias reassignment, and a manually typed preset without changing confirmed cart text.

## 2. Hand off the approved specification

- [x] 2.1 Record contract approval, validate the OpenSpec artifacts in strict mode, and confirm that both development changes point to this contract and can start without waiting for alignment. This change delivers OpenSpec and OpenAPI artifacts only.
