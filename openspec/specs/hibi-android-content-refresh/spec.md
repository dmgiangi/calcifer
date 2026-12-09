# Hibi Android content refresh

## Purpose

Give Hibi users one predictable way to reload signed-in data, without relying on a gesture alone or interrupting their current work.

## Requirements

### Requirement: A downward pull reloads the current data surface

Android SHALL allow a downward pull from the top of authenticated data content to start a read-only refresh on release after a deliberate pull. It SHALL support Shopping carts, the authenticated memberships context, pending invitations, and live cart choices in Add item, including empty lists. It SHALL NOT start a refresh during normal scrolling away from the top, from wheel rotation, behind a modal, or in sign-in, static content or confirmation-only surfaces with no data to reload.

#### Scenario: Refresh starts from the top of Shopping
- **WHEN** the user pulls past the activation threshold and releases at the top of Shopping, including when there are no carts
- **THEN** Hibi SHALL reload Shopping for the current verified space and update the memberships context

#### Scenario: Refresh stays in the foreground dialog
- **WHEN** the user performs the refresh gesture at the top of pending invitations or live cart choices in Add item
- **THEN** Hibi SHALL reload only the data owned by that dialog, without invoking an action in the underlying screen or submitting the form

#### Scenario: A drag is not a refresh
- **WHEN** the user scrolls normally away from the top, makes a short pull below the activation threshold, or drags an open selector wheel
- **THEN** that gesture SHALL NOT start a refresh

### Requirement: Refresh can be activated without a gesture

Android SHALL expose a labeled tap action to update the same data as the gesture: in Shopping Actions, in Spaces for memberships, and in the relevant data dialog actions. It SHALL be operable without swiping or rotating a wheel, including with accessibility services. Android SHALL keep a visible retry when loading fails, without showing the former persistent refresh actions in the content lists.

#### Scenario: Reload without performing a pull
- **WHEN** the user activates the labeled update action by tapping or using an accessibility service
- **THEN** Hibi SHALL run the same read-only refresh and show the same progress and result as the gesture

### Requirement: Refresh respects the current content and context

During refresh Android SHALL announce progress and display a temporary inline indicator near the top of the refreshed surface without covering controls. It SHALL not queue duplicate refreshes or repeat a mutation. It SHALL preserve usable content, selection and drafts during ordinary refresh or transient failure, and show a clear retry on failure. Responses SHALL NOT repopulate data from a former session, space or closed dialog; lost membership SHALL clear the affected data.

#### Scenario: New data arrives during a refresh
- **WHEN** a refresh succeeds while the user remains in the same context
- **THEN** Hibi SHALL update the displayed data and dismiss the indicator, preserving the open cart or selected destination only if it remains valid

#### Scenario: Refresh fails or a cart is no longer available
- **WHEN** a reload fails transiently, or successfully returns carts without the previously chosen destination
- **THEN** Hibi SHALL retain the draft and show a retry for a failure, or require an explicit new destination for a missing cart, without silently replaying or retargeting the submission

#### Scenario: The space or session changes during refresh
- **WHEN** the active membership is lost, the space or account changes, or the user signs out before a request completes
- **THEN** Hibi SHALL discard the stale result and SHALL NOT make the former context's data or progress visible in the new one
