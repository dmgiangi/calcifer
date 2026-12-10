# Design

## Context

The catalog bundle is authored independently of Android and Rust. Publication and shopping writes are backend responsibilities. The two development changes need a shared format, not a shared runtime library.

## Goals / Non-Goals

**Goals:** Approve the cross-component contract once, before implementing either side; leave a durable specification for a future generator and Android consumer.

**Non-Goals:** Implementing a validator or API, building runtime or integration fixtures, choosing storage infrastructure, defining UI search ranking, or releasing anything. Shared synthetic examples are part of the HTTP contract.

## Decisions

- The tested `app/hibi/contracts/` baseline from `add-hibi-openapi-contracts` is a prerequisite. Extend its OpenAPI document and shared examples for manifests, asset responses, caching headers/statuses and the optional Shopping write context. Document the well-formed `catalogContext` clients should send; tolerance of malformed optional context is a backend behavior checked separately, not a reason to loosen the client schema.
- OpenAPI owns HTTP paths, status codes, headers and field shapes. The [OpenSpec contract](specs/hibi-shopping-catalog-contracts/spec.md) owns the on-disk format, validator, revision semantics and comparison outcomes. `define-hibi-shopping-catalog` owns the source bundle and offline validator. `release-hibi-backend-shopping-catalog` owns publication and storage, audit, API and release. `align-hibi-shopping-catalog-integration` checks both without redefining the contract.
- Hash the actual payload bytes rather than normalized JSON or XML. That makes cache reuse and verification independent of parsing and preserves a clear distinction between format compatibility and content revision. Files such as a module README present in a source directory are not part of the transport payload.
- Use a deliberately small static SVG dialect and exact bounded decimals for v1. Expand either only with an explicit compatibility decision. The audit parser recognizes only the supported unambiguous forms; it does not try to interpret arbitrary shopping text or alter the confirmed quantity.
- The development changes start after explicit contract review and may use separate fixtures. They do not wait on a combined end-to-end test; that test gates production in the backend change after both implementation handoffs.

## Risks / Trade-offs

- **Early format choices constrain a future generator** → Keep v1 small, version future incompatibilities, and use the same validator for hand-authored and generated bundles.
- **Separate implementations may interpret examples differently** → Validate wire examples against OpenAPI, and use the OpenSpec requirements and decision table for behavior that schema cannot check.

## Review and handoff

**Approval (2026-12-10):** The contract is approved on behalf of the requester under explicit delegation, following independent technical review from the data-module and backend perspectives. The review reconstructed identical bundle bytes from the shared manifest and the named asset examples, and checked the wire and audit decisions. This records the delegated contract decision, not separate human sign-offs or runtime conformance. Both development tracks may start from this contract; combined alignment remains a release gate.

The following cases give both development tracks the same examples to implement against. They are review criteria, not results from a running application.

- **Data-module handoff:** In `app/hibi/contracts/openapi.yaml`, `x-catalog-examples.catalogManifestV1` maps each path to an asset exchange with matching bytes. For an offline validator fixture, write each asset's UTF-8 `responseText` unchanged (including the final newline) to the matching path. The `bread` presets are `[1 piece, 2 piece, 500 gram]`; `wholegrain-bread` uses `0.5 piece` with the same SVG. `0.5` is valid on disk; `5e-1`, `0.5001`, `"0.5"`, `0`, and `1000000` are not. The SVG uses a single path, `fill="none"` and `stroke="currentColor"`; reject a path with `fill`, embedded product data, or an external reference. To derive a valid no-icon fixture, omit both products' `iconId` and the icon file; keep all three JSON files. `python3 app/hibi/shopping-catalog/validate.py [bundle-directory]` will be the standalone entry point once implemented.
- **Backend handoff:** The same revision 41 payloads can seed publisher and router fixtures before the real validator exists. Hash bytes before any parsing or reserialization. Stage a changed publication without exposing it; only after activation should a v1 manifest point to the higher revision. An unchanged SVG retains its digest, and published older digests remain usable. The selector requires exactly one canonical positive decimal format number: missing, `01`, and `1&schemaVersion=1` return `400`; well-formed `2` with no publication returns `404`, without falling back to v1. The manifest uses a strong opaque ETag and revalidation; files are immutable, and errors are not cached. A matching conditional request is bodyless and repeats the ETag and cache policy. V1 manifest and client context name format `1`; the selector syntax allows well-formed future format numbers. Revision bounds and spelling of wire fields are in OpenAPI, not a second schema here.
- **Provenance handoff:** `itemWithCatalogPreset` reports a catalog selection; an ID is required for that source and omitted for manual input. `itemWithManualPresetText` reports both sources as manual, yet `Pagnotta` unambiguously resolves to `bread` in v1 revision 41 and `500 g` is present among that product's presets. The confirmed texts remain `Pane` / `Pagnotta` and `500 g` respectively. Reported origins are not verified availability; neither is returned in the public item. An APK snapshot claiming verifiable provenance must carry published manifest and matching bytes, not mint a revision. The latest compatible server revision is captured at save time; neither a client background refresh nor a later publication changes the original audit result.

| Case | Expected result |
| --- | --- |
| `bread` and `wholegrain-bread` share `bread-loaf.svg` | The validator accepts separate product IDs with names in both locales and one static SVG without product metadata. Presets stay on each product. |
| A new publication adds Banane, leaving the bread SVG unchanged | The manifest has a higher revision with unchanged `schemaVersion`; the SVG digest is identical and the bytes for those digests are reusable. |
| A valid bundle contains no icon references or icon directory | The validator and publisher accept it. Only the product file and two locale files appear in the manifest. |
| `500 g` is typed for a known product with that preset | Source is manual; preset availability is present. |
| An alias moves from one product to another | Compare the original product ID in the newer revision, not the new owner of the alias. |

### Audit decision table

Every row assumes a valid create-item request with a nonempty confirmed quantity. The item and its confirmed text are saved in every case. A blank quantity is always `not_applicable`; when a revision is known and a product is absent there, quantity is also `not_applicable` for that revision.

| Reported context | Reported revision stored | Latest compatible revision stored | Availability outcome |
| --- | --- | --- | --- |
| Absent or non-object | None | None | Both sides `unknown`. |
| Object with valid revision and supported format, but invalid locale or another schema error | Yes | Yes, if available | Both sides `unknown`; do not record an input origin. |
| Object with malformed revision and valid supported format | None | Yes, if available | Both sides `unknown`; do not record an input origin. |
| Object with valid revision but missing, invalid, or unsupported format | Yes | None | Both sides `unknown`; no comparison without a supported format. |
| Valid context, draft revision unknown or belonging to a different format | Yes | Yes, if available | Both sides `unknown`. Do not treat unavailable draft data as a confirmed no-match, even if the server's catalog matches the text. |
| Valid manual context: `Banane` has no match at draft revision 41 but resolves at server revision 42 | Yes | Yes | Product `absent` / `present`; quantity `not_applicable` in draft and compared with the server product's presets if parseable. |
| Valid manual context: `Pagnotta` resolves to `bread` at 41, but the alias names `wholegrain-bread` at 42 | Yes | Yes | Compare `bread` at both revisions. If 42 removed `bread`, product is `absent` and quantity `not_applicable` there; do not compare with the new alias owner. |
| Valid manual context: `Pagnotta`, `500 g`, and `bread` with a 500 g preset at both revisions | Yes | Yes | Product and quantity `present` at both revisions; keep `quantitySource=manual` and the exact confirmed text. If only the preset disappears at 42, product is still `present` and quantity is `absent` there. |
| Valid context, but `Pagnotta` matches multiple draft products, or a claimed `wholegrain-bread` selection does not match that product's name/aliases in the draft | Yes | Yes, if available | Both sides `unknown`; valid reported origins are not proof of a verified selection. Do not retry the text against the server revision. |

The reader should distinguish `0,5 pezzi` in Italian (`0.5 piece`) from the same comma decimal in English (unparseable), and from `1 000 g` or `500 g + 1 pezzo` (unparseable in either locale). `0.500 g` compares as `0.5 gram`; `+1 g`, `0 g`, and `0.5000 g` are outside the v1 comparison grammar. An unparseable nonempty quantity is `unknown` where the product is present; the input still saves.

Saved-item labels and icons, and search-suggestion ordering, remain frontend decisions; the audit rules above are not search or presentation rules. Both `define-hibi-shopping-catalog` and `release-hibi-backend-shopping-catalog` explicitly depend on approval of this contract. After approval each can start from the examples independently: alignment needs both implementation handoffs and gates the backend rollout, not development start. A future Android catalog change will use the shared wire examples to verify manifest and asset consumption and catalog-aware item requests. The current Android tests cover only the existing Shopping API.

## Migration Plan

None. This change produces reviewed OpenSpec and shared OpenAPI contract artifacts; catalog conformance tests that require the new endpoints run when the endpoints are implemented.
