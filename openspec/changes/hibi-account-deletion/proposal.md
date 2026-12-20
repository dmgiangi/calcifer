# Proposal

## Why

Hibi users need a way to permanently delete their account and associated personal data without relying on the Android installation. A public deletion path is also needed for Google Play, but closing one account must not remove the shopping lists that other household members still use.

## What Changes

- Add one backend operation for account deletion. Verify the requester, sever sign-in bindings, revoke all Hibi sessions and pending invitations issued by the account, end its memberships and remove account-specific data. Keep only the historical references and shared non-personal content that are still needed. Support both journal-managed recovery that reapplies deletions and an explicit database-only rollout that accepts their possible reappearance after a disaster restore.
- Permanently delete a space and all its child data when the last membership ends, whether through voluntary departure or account deletion. Do not treat deletion of an account as a blanket cleanup of unrelated spaces.
- Add **Elimina account** as the fourth action on Android's Account wheel, after Theme, Language and Sign out. Confirm and show the result in the app, without opening a browser.
- Convert `app/hibi/website` to React, TypeScript and Vite, retaining the public Hibi visual style and existing public pages. Add an **Accedi** entry and a direct `/delete-account` page that verifies the existing Hibi account with Google, does not register accounts, and shows only **Cancella account** as the signed-in account action. Ask for explicit confirmation before deleting.
- Align the public privacy notice with the verified deletion and retention behavior. Prepare the public URL for Play Console, but do not publish, deploy or submit it as part of this proposal.

## Capabilities

### New Capabilities

- `hibi-account-deletion`: Shared deletion lifecycle, Android and web confirmation flows, and recovery behavior for both journal-managed and database-only deletion.

### Modified Capabilities

- `hibi-account-identities`: Stable identity bindings apply only during an account's lifetime; eligible registration after deletion creates a distinct account.
- `hibi-section-navigation`: The Android Account wheel exposes four direct actions in order, including account deletion.
- `hibi-shared-spaces`: Preserve access for remaining members and delete the entire space as soon as it loses its last active member.
- `hibi-shared-shopping`: Ordinary item or cart removal still archives atomically; removing the last membership purges all Shopping data for the deleted space, including its archive.
- `calcifer-public-sites`: The canonical Hibi site exposes the deletion entry and current privacy information while keeping the existing public pages and API roles separate.

## Impact

- Rust/PostgreSQL backend, HTTP contracts, Google identity and Hibi session handling, backup and restore operations.
- Android Compose Account wheel, dialog, localization, authenticated state and integration tests.
- Hibi public website build, site image and Cloud-only routing, Google web origin configuration, and local/browser acceptance. No changes to Calcifer Studio, the Home cluster, or other identity clients.
- Visual references: [Android Account wheel](mockups/hibi-eliminazione-account-android.svg), [web desktop](mockups/hibi-account-web-desktop.png), [web mobile](mockups/hibi-account-web-mobile.png).
