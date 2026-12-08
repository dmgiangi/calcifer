# Proposal

## Why

Hibi's Shopping preview does not let members organize real purchases together. Named carts make it possible to keep shopping lists for different stores or purposes in one shared space.

## What Changes

- Replace the Shopping preview with a single scrolling list of user-created carts. At most one cart expands inline; opening another closes the previous one.
- Add a bottom-left Actions wheel for creating carts and adding items. Use the open cart as the destination or ask the user to choose one.
- Expose explicit removal for items and carts from a long-press context menu, with confirmation for deleting a cart and its items.
- Store carts and items on the existing Hibi backend, available only to current members of the owning space. No deployment in this change.

## Capabilities

### New Capabilities

- `hibi-shared-shopping`: Persistent space-scoped carts and items, plus the Android Shopping accordion and actions.

### Modified Capabilities

None in the archived baseline. Builds that also include the in-flight `hibi-section-navigation` change replace its Shopping preview; other section previews remain unchanged.

## Impact

Hibi Android's section shell and authenticated API client, Hibi API routes and PostgreSQL schema, and focused Android/backend tests. No issuer, account grant, widget, dependency, or cluster changes.
