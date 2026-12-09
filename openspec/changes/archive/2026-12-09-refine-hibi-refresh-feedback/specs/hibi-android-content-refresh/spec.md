# Spec Delta

## ADDED Requirements

### Requirement: Sections reveal refresh progress through the pull

On signed-in sections, a deliberate pull SHALL progressively open space beneath the fixed section header. At the activation threshold, Android SHALL show **Release to refresh** in the progress pill and SHALL NOT start the refresh read until the user releases a qualifying pull. In Shopping, initial loading and active refresh SHALL reuse the same pill with **Loading…** and **Refreshing…**, respectively. When the refresh finishes or the pull is cancelled, the reveal SHALL fade and collapse without resetting the list's scroll position. These transitions SHALL respect the system animation scale, including when animations are disabled.

#### Scenario: A section gives feedback before and after release
- **WHEN** the user pulls from the top of a signed-in section to the threshold, then releases
- **THEN** the content SHALL follow the pull beneath the fixed header and **Release to refresh** SHALL appear before any refresh read starts; on release, **Refreshing…** SHALL replace the cue, then the indicator SHALL fade and the gap collapse when the read finishes without scrolling the list back to the top

#### Scenario: A pull is cancelled or released below the threshold
- **WHEN** the user cancels a pull or releases below the threshold
- **THEN** the gap SHALL close without starting a refresh or resetting the scroll position

#### Scenario: Shopping loads for the first time
- **WHEN** Shopping is waiting for its initial cart data
- **THEN** it SHALL show **Loading…** in the same progress pill used for refresh and dismiss it when the load resolves

## MODIFIED Requirements

### Requirement: A downward pull reloads the current data surface

Android SHALL allow a downward pull from the top of authenticated data content to start a read-only refresh on release after a deliberate pull. It SHALL support Shopping carts, the authenticated memberships context, pending invitations, and live cart choices in Add item, including empty lists. When Shopping is at the top, the pull SHALL be available across the usable page, including the section title, cart headers, and blank space. It SHALL NOT start a refresh during normal scrolling away from the top, from wheel rotation, behind a modal, or in sign-in, static content or confirmation-only surfaces with no data to reload.

#### Scenario: Refresh starts from the top of Shopping
- **WHEN** the user pulls past the activation threshold and releases at the top of Shopping, including when there are no carts
- **THEN** Hibi SHALL reload Shopping for the current verified space and update the memberships context

#### Scenario: A Shopping pull starts outside a cart row
- **WHEN** Shopping is at the top and the user starts on the section title or blank page space, pulls past the activation threshold, and releases
- **THEN** Hibi SHALL refresh the same Shopping and membership data as a pull from a cart row

#### Scenario: Refresh stays in the foreground dialog
- **WHEN** the user performs the refresh gesture at the top of pending invitations or live cart choices in Add item
- **THEN** Hibi SHALL reload only the data owned by that dialog, without invoking an action in the underlying screen or submitting the form

#### Scenario: A drag is not a refresh
- **WHEN** the user scrolls normally away from the top, makes a short pull below the activation threshold, or drags an open selector wheel
- **THEN** that gesture SHALL NOT start a refresh

### Requirement: Refresh can be activated without a gesture

Android SHALL expose labeled refresh actions in Spaces for memberships and in the relevant data dialogs, operable without swiping or rotating a wheel, including with accessibility services. When Shopping can refresh, Android SHALL expose the custom accessibility action **Refresh shopping** on the Shopping section heading. It SHALL reload the same data as the gesture without adding a visible refresh command to Shopping Actions. Android SHALL keep a visible **Retry** when loading fails, without showing persistent refresh actions in the content lists.

#### Scenario: Reload without performing a pull
- **WHEN** the user activates the labeled update action by tapping or using an accessibility service
- **THEN** Hibi SHALL run the same read-only refresh and show the same progress and result as the gesture

#### Scenario: Refresh Shopping from its heading
- **WHEN** refresh is available and an accessibility service invokes **Refresh shopping** on the Shopping heading
- **THEN** Hibi SHALL reload the current verified space's Shopping data and the memberships context with the same feedback as the pull, without exposing a Refresh command in Shopping Actions
