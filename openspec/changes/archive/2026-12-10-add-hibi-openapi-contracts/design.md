# Design

## Context

Rust exercises Shopping through the Axum router with a disposable PostgreSQL fixture. Android's `HibiShoppingTest` exercises request construction and response decoding with a local fake. The change shares their HTTP baseline, not their harnesses.

## Goals / Non-Goals

**Goals:** Capture the current wire format once, make both suites detect drift, and establish a place for future HTTP contracts.

**Non-Goals:** Changing Shopping behavior, documenting unrelated endpoints, generating runtime clients, testing against a deployed server, or implementing the shopping catalog.

## Decisions

- Put `openapi.yaml`, named synthetic wire examples and a README under `app/hibi/contracts/`. Use OpenAPI 3.1 and resolve schemas and examples locally. Keep Rust and Android test code in their respective projects; the Android app must not ship contract files in its production APK.
- Inventory the current router, serializers and OpenSpec behavior before writing the contract. Cover the five existing Shopping operations. Verify required, omitted and nullable fields independently for requests and responses rather than assuming symmetry; document the actual error bodies and bodyless `204` responses.
- In Rust, run requests from the shared examples against the real router and validate the actual status, media type and body against the relevant OpenAPI operation. Use deterministic test data or match generated identifiers by schema and relationships, not literal equality. Keep authorization, persistence and other behavioral assertions in the existing tests.
- In Android, use the same examples in a test-only fixture that captures the real request builder output, validates it against the relevant operation, and feeds the example responses through the actual parser. Match method, path, body and expected status; use the existing instrumentation harness without requiring a running backend.
- Check contract and example consistency in the verification workflow. Choose validation tooling during apply based on support for the OpenAPI features used; use existing tooling where possible and seek approval before adding a dependency. Demonstrate drift detection in each suite, for instance by substituting a wrong field name on the Rust side and rejecting a valid omitted or nullable field on the Android side where the baseline allows it.
- OpenAPI is the source for wire shape; OpenSpec remains the source for behavior that schema cannot enforce. The next change adds catalog manifest/assets and `catalogContext` to OpenAPI, while the bundle-on-disk and audit semantics remain separate.

## Risks / Trade-offs

- **Tests pass against hand-written copies** → Load the same examples from the shared package and verify them against the OpenAPI document; do not duplicate fixtures in Gradle or Cargo sources.
- **Database test is skipped by default** → Document and run the explicit disposable-PostgreSQL verification path, alongside the Android and contract checks. Do not report skipped coverage as a pass.

## Migration Plan

None. This change records and verifies existing wire behavior without changing it.
