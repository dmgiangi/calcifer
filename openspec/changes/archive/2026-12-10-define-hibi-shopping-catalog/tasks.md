# Tasks

Start after approval of `agree-hibi-shopping-catalog-contracts`. No backend work or integration result is required to start.

## 1. Standalone data module

- [x] 1.1 Create `app/hibi/shopping-catalog/` and document the v1 layout, required and optional fields, supported units, and offline validation command; verify that the documentation describes an output contract a future generator can follow without knowing Android or the backend.
- [x] 1.2 Add the Pane and Pane integrale reference entries, both locale files, and one outline bread SVG; verify that the products have different IDs and localized names, share the SVG by ID, and that Pane exposes its three ordered presets without storing product metadata in the SVG.

## 2. Validation

- [x] 2.1 Implement the dependency-free standalone validator for the built-in catalog or a supplied bundle directory; verify that the checked-in bundle exits successfully and that an inconsistent bundle reports the file and affected record or field with a failing exit code.
- [x] 2.2 Add focused tests for the v1 acceptance rules: shared SVG references, absent optional fields, a valid bundle with no icon references and no `icons/` directory, unsupported versions, duplicate IDs or keys, missing and orphaned locale entries, invalid SVG references or SVG dialect, and invalid decimal values or units. Run the validator and module tests and hand off the validated bundle and validator command to `align-hibi-shopping-catalog-integration`.
