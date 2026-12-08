## Why

The existing Android screen proves authentication and shared spaces but does not represent daily use. Hibi needs section-first navigation that makes the current data boundary clear.

## What Changes

- Replace the authenticated technical home with section-first navigation: Tasks, Notes and Alarms are previews, and Shopping uses the shared list when `hibi-shared-shopping` is included. Use rotating quarter-circle wheels for Spaces, Account and Shopping Actions, with fixed angular spacing, manual drag even for one item, a tap path to overflow items, and a compact list fallback. Use a semicircle only for Sections at the bottom center.
- Expose the active space in the centered header, keep space switching and direct dialog actions in the top-left selector, and remember the last section and eligible space per Hibi account.
- Remove Diagnostics and the server-time action from Android. Account retains Sign out and offers the installation-local Terra and Forest themes. Verify authenticated Android behavior through the protected spaces API instead; keep `GET /api/v1/time` as a deprecated backend compatibility route.
- Keep new section features other than the separately specified Shopping flow, and shared space colors and icons, out of this change.

## Capabilities

### New Capabilities

- `hibi-section-navigation`: Authenticated section navigation and per-account destination restoration.

### Modified Capabilities

- `hibi-authenticated-end-to-end`: Verify browser authentication and session renewal through protected spaces instead of the Android time check; retain the old route with a `Deprecation` header.

## Impact

Android Compose screens, local display preferences, authenticated integration verification, and the Hibi backend time-response header and operations guidance. No change to API authorization, widget, issuer, deployment or account grants.
