# Design

## Context

The Compose shell wraps a lazy Shopping list and regular scrollable content. Shopping and Spaces already load their data through authenticated, scoped state holders, but use separate refresh controls. Pending invitations and Add item reuse the same state through centered dialogs. The section shell, selectors, themes and Shopping accordion already exist; this change builds on them rather than redefining navigation.

## Goals / Non-Goals

**Goals:** Share one refresh gesture, presentation and accessibility pattern across scroll containers; keep refresh read-only and preserve valid state; carry the reviewed Shopping mockup into both palettes and font scales.

**Non-Goals:** No service or route changes, new dependency, widget changes, new section features, or redesign of the selectors or item menus.

## Decisions

1. **One Compose refresh container per foreground data owner.** Use Compose's existing scroll and gesture primitives to recognize a vertical pull only when the content cannot scroll upward, trigger on release beyond the threshold, and support short and empty lists. Keep presentation and gesture state separate from the existing data operations. A global pointer handler would compete with wheels, nested scrolling, Android gestures and form controls; it would also accidentally reload the background under a dialog.
2. **Wire reads by context, not by individual control.** Shopping refresh checks the shared membership context and reloads carts for the same still-valid space. The authenticated shell also offers membership refresh without an active space; static section previews have no section-specific refresh. Pending invitations reload invitations for the current verified space; Add item reloads cart choices without clearing input or auto-selecting another cart. A read-only reconciliation retries an uncertain result rather than repeating creation, submission, deletion or revocation. This reuses the current API and state boundaries rather than introducing refresh endpoints.
3. **Separate initial load, user refresh and mutation.** Indicate refresh with a small transient `Refreshing…` status near the top of the foreground content, under the fixed section or dialog title, and announce it without moving accessibility focus. Preserve the last usable snapshot for transient errors and show an inline `Retry`. Keep the gesture and tap entry point on the same in-flight path; suppress duplicate requests and discard stale results on section, dialog, space or session changes. Keep close/back available according to the existing dialog rules.
4. **Keep the gesture optional.** Use a labeled `Refresh` entry in Shopping Actions, a `Refresh spaces` entry in Spaces, and a labeled refresh action in the relevant dialogs, outside their lists. Keep the tap fallback usable in the wheel's compact list and accessible with TalkBack. Error-only retry stays visible; removing it would make failures harder to recover from.
5. **Use the reviewed B + bullets presentation.** Remove the section header rule without shifting the corner controls; remove Shopping list rules except for the inset one below the open header, using existing theme line color. Add roughly 8–10 dp to the previous product start inset and reserve a small start-side column for a decorative dot. Keep quantity on the trailing side when space allows; let long text and quantities wrap without horizontal scrolling or shrinking the row's touch target. Keep the selected tint, chevron and existing cart/item semantics. The alternative of retaining a rule under all carts adds lines without helping distinguish the expanded contents.

## Risks / Trade-offs

- **Accidental refresh or an inaccessible gesture** → Test normal scrolling, wheel rotation, modal isolation, empty content and labeled tap paths; announce progress and errors.
- **Data arriving after a context change** → Keep the current account, membership, space and dialog ownership checks; do not restore stale or unauthorized content.
- **Dots or tighter rows mistaken for controls** → Keep bullets visual only, preserve row semantics and touch targets, and review both themes with large text and long product names.

## Migration Plan

There is no data migration. Verify the interaction and visual treatment on the offline `design` build and run focused Android tests before any separately approved release. Reverting the Android change restores the former UI without changing server data or contracts.
