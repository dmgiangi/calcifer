# Tasks

## 1. Signed-in section refresh

- [x] 1.1 Move pull detection to the usable page while respecting scroll position, wheel and modal boundaries. `HibiSpacesTest` exercises Android swipes starting on the Shopping title, a cart header, and blank space; short swipes do not reload.
- [x] 1.2 Add the shared reveal and reuse the pill for initial loading and refresh; keep the dialog path unchanged. `HibiPullRefreshTest` checks the fixed header, threshold cue before a read, refresh on release, animated collapse, retained scroll offset, and progress semantics. The design tests check **Loading…** and **Refreshing…**.

## 2. Shopping controls and layout

- [x] 2.1 Keep only **New cart** and **Add item** in Shopping Actions, move refresh to the heading's custom accessibility action when available, and retain visible **Retry** on failure. `HibiSpacesTest` exercises the action on empty Shopping, its absence during refresh, the wheel contents, and retry with existing content retained.
- [x] 2.2 Center **Carts** independently of the accessible trailing count and tune the gaps around the pill. The existing design geometry assertions check alignment, the accessible count, and non-overlap between heading and count, including large-font fixtures; use the default-scale captures to review the optical gaps.

## 3. Design preview and verification

- [x] 3.1 Keep simulated asynchronous reads inside the offline design fixture. The design launcher test pulls from the title, sees **Refreshing…** with sample content still visible, and waits for the pill to disappear; production code adds no delay.
- [x] 3.2 Verify isolation: `HibiSpacesTest` checks pull-to-refresh in Add item preserves the draft without submitting it or reloading memberships, and a pull with the wheel open does not reload either Shopping or memberships.
- [x] 3.3 Fresh Android 16 (`hibi-api36`) verification passed: 61 instrumented tests on the integration variant, a focused rerun of the two strengthened dialog/wheel tests, 7 design tests, and `lintIntegration` and `lintDesign`. The reveal collapses with animation scale set to zero. Design checks cover heading centering with and without the count and no overlap at 200% font scale. The fresh normal-scale capture matches the reviewed capture byte for byte (21 px above and 20 px below the pill).
