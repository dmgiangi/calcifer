# Tasks

## 1. Establish the baseline

- [x] 1.1 Inventory the five existing Shopping operations against the backend, Android and existing tests. Add `app/hibi/contracts/openapi.yaml` and document the current requests, responses, authentication and error shapes without changing runtime behavior.
- [x] 1.2 Add named synthetic examples covering success and relevant errors, including optional fields as currently handled and a bodyless delete. Add a local check that validates the OpenAPI document and its examples against the corresponding operations.

## 2. Verify both sides

- [x] 2.1 Use the shared contract and fixtures in Rust Shopping router tests and validate actual responses. Preserve existing behavioral checks and run the test with a disposable PostgreSQL fixture.
- [x] 2.2 Use the same contract and fixtures in Android Shopping tests to check actual request construction and decode shared responses, without an HTTP backend. Keep the assets test-only and run the focused suite.
- [x] 2.3 Demonstrate that each suite fails for intentional contract drift, document how to run the checks in the contract README, and wire them into the relevant project verification workflow. Verify that no application behavior changed and hand off the baseline to `agree-hibi-shopping-catalog-contracts`.
