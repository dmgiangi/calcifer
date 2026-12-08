# Design

## Context

The existing section-first Android shell already has an active space and a reusable corner wheel. Hibi's Rust API uses PostgreSQL and enforces active space membership independently of Android.

## Goals / Non-Goals

**Goals:** Display shared lists inline and make the active cart explicit when adding an item. Keep shopping data tied to a verified space and prevent late responses from leaking between spaces or sessions.

**Non-Goals:** Store integrations, checkout, completion groups, realtime updates, changes to registration or deployment.

## Decisions

- Use two related tables with stable IDs and a cascade for cart deletion. Require active membership on every operation inside the space lock used by membership edits; scope deletes through the full space/cart/item path.
- Use `GET` and `POST` on `/api/v1/spaces/{space}/shopping/carts`, `DELETE` on `.../carts/{cart}`, `POST` on `.../carts/{cart}/items`, and `DELETE` on `.../items/{item}`. Listing returns `{carts: [{id, name, items: [{id, name, quantity, note}]}]}`. Create returns its entity and delete returns no content. Empty quantity or note is stored as absent.
- Load one snapshot while Shopping is active; refresh explicitly and after committed mutations as needed. No local shadow writes or realtime connection. Scope UI state to the active session and space, including expansion and pending dialogs.
- Keep one scroll, one open cart, and a separate visible Actions control at bottom left using the existing wheel and compact tap fallback. The Add item dialog preselects the open cart and lets users change it inline without resetting the draft or switching the open cart. Give long press an accessible action as well.

## Risks / Trade-offs

- Whole-list snapshots keep the accordion simple but may need pagination if spaces grow substantially. Revisit when usage warrants it.
- Long press is easily missed. Give rows an accessible named action and communicate the gesture in the UI.
- Concurrent edits may remove a selected cart. Refresh and let the user retry instead of silently changing the destination.

## Migration Plan

Add forward-only tables in the existing migration sequence. Deploy the compatible backend before distributing the new client in a later approved rollout. Existing clients and paths remain usable; do not remove tables on client rollback.
