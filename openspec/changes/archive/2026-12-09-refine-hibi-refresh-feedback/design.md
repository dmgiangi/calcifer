# Design

## Context

`06239bf` attached refresh to a scroll viewport and showed the progress indicator only after refresh began. Its existing read path already scopes requests to the current session and space, suppresses overlapping requests, and keeps foreground dialog reads separate. This follow-up records the unstaged Android changes without altering that read path. See [proposal.md](proposal.md) for motivation.

## Goals / Non-Goals

**Goals:** Share one reveal across signed-in section screens, keep existing request guards and scroll state, and make the feedback observable in the offline design build.

**Non-Goals:** No changes to dialog gesture or submission behavior, refresh data ownership, backend contracts, or release delivery.

## Decisions

1. **Observe the page, not just the list.** Put `hibiPullRefresh` on the signed-in page column and use the actual list or section scroll state to check that content is at the top. Recognize downward overscroll from scrollable children and unconsumed downward touch movement from the title or blank areas. Keep corner controls above the pull target and disable the page path while a wheel or blocking dialog is open. A list-only listener misses the title; intercepting all touches would compete with scrolling, controls, and long presses. Dialogs keep their existing scroll-only gesture path and inline refresh behavior.
2. **Reserve a measured slot below the fixed header.** `HibiProgressReveal` measures the shared pill and opens a proportional gap above the body. Retraction closes the gap before passing upward motion to the list. The threshold cue becomes the active progress label on release; the shared pill also renders initial loading. Compose animates opacity and height for settling using the system animation scale. Active progress uses polite, indeterminate semantics; fading-out feedback is hidden from accessibility. Keeping the slot outside the list and retaining the same scroll state avoids a leading list item that shifts indices or an overlay that covers controls.
3. **Separate refresh from creation and balance the heading.** Route the Shopping heading's custom accessibility action to the same guarded request as the pull and retain visible, error-only retry. Keep only the two creation commands in Actions instead of adding a persistent list control. Use equal side columns around **Carts**, with the count end-aligned and labeled for accessibility, so the count cannot pull the title off center or overlap it. Tune the optical gaps around the measured pill rather than fixing its height and risking large-text clipping.
4. **Keep simulated latency inside the design variant.** The fixture transport runs on a background worker and briefly delays its space reads so the preview can draw the loading and refreshing frames. Delaying the shared request path would make real users wait and is not needed for the test fixture.

## Risks / Trade-offs

- A page-level gesture could compete with a cart tap, a long press, or a wheel drag → require a deliberate downward touch from the top and keep disabled or foreground-only gesture boundaries. Cover title, cart header, blank area, and short pulls with Android input tests.
- A progress slot could move the header, reset scroll, or crowd large text → keep the header outside the reveal, keep the body's scroll state, and check changing geometry and large-font layouts with fixture data.

## Migration Plan

No app, data, or release migration is required. The deltas target the specs at `06239bf`: add the reveal requirement once and update the existing refresh gesture, accessibility, and Shopping requirements. Preserve unaffected scenarios when synchronizing the specs.
