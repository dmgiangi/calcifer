# Design

## Context

Android already has a Shopping dialog with cart selection, a free-text draft, and retry handling. The public catalog API serves an immutable manifest and content-addressed objects. The protected Shopping API accepts `catalogContext`, and `shopping_items` already stores both the reported and resolved product IDs. Current item responses contain the original text, quantity and note.

## Goals / Non-Goals

Use the existing Compose, locale, Shopping and HTTP conventions. Keep catalog updates independent of the add-item transaction. Keep user-entered content intact and share only the verified product association needed for display. See the [proposal](proposal.md) for scope.

## Decisions

1. **Catalog snapshots.** Seed the APK with a manifest and files from a verified published revision. Preserve those exact bytes and keep subsequent APK builds independent of in-progress generation. Revalidate `GET /api/v1/shopping/catalog/manifest?schemaVersion=1` on entry to Shopping and on foreground return while Shopping is active, with a single refresh in flight per origin. Use the existing anonymous HTTPS transport conventions and a separate Shopping catalog cache. Send `If-None-Match` for the active snapshot, reuse objects by SHA-256, and stage and verify each changed file before activation. Validate paths, required files, references and the restricted SVG format. Store the active revision and ETag together so an interrupted download can be retried. Keep the highest verified snapshot for the configured origin. Build search data once per revision and locale so typing stays local and responsive.
2. **Draft flow.** Extend the existing add-item dialog and preserve cart selection, note, retry and submission feedback. Capture the revision and effective app locale when the dialog opens. Search names and aliases with case and whitespace normalization. Use exact matches before prefixes and other deterministic partial matches. Provide a separate manual action throughout the flow, with the ordering described in the specs. A selected product carries its own ID and localized name. Going back preserves the query, cart destination and note. Changing the product clears quantities associated with the previous selection. Preserve the existing missing-cart recovery behavior and show the two-step layout in the [archived mockups](../archive/2026-12-10-define-hibi-shopping-catalog/mockups/panoramica.png).
3. **Quantity and provenance.** Keep quantity text as the write contract. Render the preset labels using the draft locale and the existing decimal grammar for `piece` and `gram`. Add `catalogContext` to the authenticated save request when a verified snapshot supported the draft, including a manual draft with that snapshot. Its revision and locale come from the draft, and its product and quantity sources describe explicit user actions. Any edit of a selected quantity changes its source to manual, and clearing it uses `none`. With no usable snapshot, send the existing write fields. Keep confirmed text, quantity and note independent of the catalog refresh.
4. **Shared cart display.** Add optional `catalogProductId` to the shared item response for an explicit catalog selection with a stored verified ID. Use the same rule for create and cart reads. Keep selection eligibility in the backend and reuse the stored association, including for historical revisions. Android looks up that stable ID in its active snapshot and uses the viewing locale. Render the icon through the supported outline SVG subset and tint it with the app theme. When a translated product name differs, show the original name underneath. An unavailable association uses the original row text, and a product with no usable icon uses the usual bullet. Add labels to the existing English and Italian message snapshots.

## Risks / Trade-offs

- A catalog update can arrive while a person is confirming a product. Holding a snapshot in the draft prevents mismatched IDs, labels and audit data.
- Shared icons and overlapping aliases can be ambiguous. Search rows are keyed by product ID, and the cart renders by an ID verified by the backend.
- A rollout can briefly pair different app and API versions. The association is optional, old Android builds decode the existing fields, and a new build can read an item without the association.
- The catalog is remotely delivered. Verify SHA-256 and supported content before activation and keep download or parse failures off the UI path.

## Migration Plan

First test against disposable PostgreSQL and an Android fixture in both languages. Publish the compatible backend with the current Shopping revision and exact historical manifests. Use the existing release chain and same-revision deployment procedure. Then build a signed Android APK with a higher version code and verify an in-place upgrade on the Samsung. Verify manual entry, preset entry and a shared cart viewed in each language. Keep the old client path usable throughout release and follow the existing backend runbook for recovery.
