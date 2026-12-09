# Proposal

## Why

The pull-to-refresh introduced in `06239bf` gives little feedback before release and can miss a pull that begins outside the Shopping list. Make refresh feel continuous across the page while keeping an accessible alternative and reserving Shopping Actions for cart and item creation.

## What Changes

- Let a deliberate pull start anywhere in the usable Shopping page at the top, including its title and blank space. On signed-in sections, reveal progress below the fixed header, cue **Release to refresh** at the threshold, and start the read only on release.
- Reuse the progress pill for **Loading…** and **Refreshing…** in Shopping. Fade and collapse the reveal on completion or cancellation, respecting the system animation scale and preserving the list's scroll position.
- Keep only **New cart** and **Add item** in Shopping Actions. Offer **Refresh shopping** as a custom accessibility action on the Shopping heading when refresh is available, and keep a visible **Retry** after failure.
- Center **Carts** independently of the accessible trailing count. Aim for matching optical gaps of about 8 dp above and below the pill at normal font scale, with no overlap at larger sizes.
- Let the offline design preview demonstrate asynchronous refresh without adding a production delay. Keep existing dialog refresh behavior.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `hibi-android-content-refresh`: Page-wide Shopping pull, shared section reveal and progress, and the Shopping heading accessibility action.
- `hibi-shared-shopping`: Creation-only Shopping Actions and Shopping heading, count, and progress spacing.

## Impact

Hibi Android's signed-in Compose screens, offline design preview, and associated UI tests. No backend, API, dependency, or release changes.
