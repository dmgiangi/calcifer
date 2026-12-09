# Tasks

## 1. Shared refresh interaction

- [x] 1.1 Add the Compose refresh container and temporary accessible feedback for scrollable, short and empty data surfaces. Verify that a deliberate pull from the top requests one refresh, while a short pull, scrolling away from the top or rotating a selector does not.
- [x] 1.2 Wire Shopping and membership reads to foreground refresh and their labeled Actions/Spaces alternatives. Verify that gesture and tap use the same path, that empty lists can refresh, and that overlapping operations do not queue duplicate reads or replay writes.
- [x] 1.3 Apply foreground refresh to pending invitations and Add item cart choices; keep labeled dialog actions and error-only retry. Verify the modal does not refresh its background or submit any draft, and that a missing cart requires explicit selection before Add item can submit.
- [x] 1.4 Verify failures preserve previously usable data and show retry; exercise delayed responses across dialog dismissal, space or account changes, sign-out, and membership loss. Assert that old progress or data never appears in the new context and no write is retried implicitly.

## 2. Shopping visual cleanup

- [x] 2.1 Remove the section title rule, cart count and row rules, and permanent long-press instruction and list refresh controls. Keep the single inset rule beneath the open cart, preserve accordion and context actions, and check the open/closed states against the two Shopping requirements.
- [x] 2.2 Add the small product inset and decorative bullets while keeping quantities trailing. Verify that bullets are not announced or interactive, context menus still work without the hint, and large text and long product names wrap without clipping or reducing touch targets.

## 3. Review on Android

- [x] 3.1 Run focused Compose UI checks with the `integration` variant on a dedicated emulator. Review Shopping and the refresh indicator in the offline `design` variant in Terra and Forest, light and dark, and with large text; capture only fixture data for visual review. Record outcomes, including normal scroll, empty and error states, and the tap alternative.

### Verification results

- Android 16 (`hibi-api36`): 55 integration tests passed across `HibiPullRefreshTest`, `HibiSpacesTest`, and `HibiSessionTest`, covering normal scrolling, empty data, retry, tap refresh, and stale responses.
- Android 16 offline design: 6 tests passed. Reviewed fixture-only screenshots before and during refresh in Terra and Forest (light and dark), and in Forest at 200% font scale. Long product names wrap and quantities remain readable.
- `lintIntegration` and strict OpenSpec validation passed. No release or physical device was updated.
