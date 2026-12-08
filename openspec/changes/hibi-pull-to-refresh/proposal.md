# Proposal

## Why

Shopping repeats visual separators and leaves a refresh button and a long-press hint in the list even when nothing needs attention. Hibi should make refreshing feel the same wherever it shows live data, while putting the focus back on the carts and their items.

## What Changes

- Add pull-to-refresh at the top of signed-in surfaces with data to reload: Shopping, space memberships, pending invitations, and the live cart choices in Add item. Show a temporary indicator on the surface being refreshed and keep the last usable content visible during ordinary refreshes.
- Remove the standing **Refresh carts** and **Refresh invitations** buttons from the data views. Keep a labeled tap alternative in the relevant menu or dialog actions and a visible, read-only retry when loading fails. Do not add a refresh gesture to the sign-in screen, static previews with no data of their own, or dialogs that only collect input or confirm an action.
- Apply the reviewed Shopping variant B: remove the rule below the shared section title and the permanent long-press hint. Keep one short rule below the expanded cart header only, lightly indent its products, and use small decorative bullets with quantities aligned to the end of the row. Preserve existing cart options and confirmation behavior.

## Capabilities

### New Capabilities

- `hibi-android-content-refresh`: Consistent, accessible refresh and recovery for Hibi's signed-in data surfaces.

### Modified Capabilities

- `hibi-shared-shopping`: Define the visual grouping of the accordion and remove persistent refresh and long-press helper text without removing the underlying actions.

## Impact

Hibi Android's Compose section shell, Shopping and Spaces surfaces, their existing state and request paths, and focused UI tests in the `integration` and `design` variants. This builds on the section shell already in use in `hibi-section-navigation` without changing its destinations or selector behavior. No backend, authentication protocol, deployment, or new dependency is planned.
