# Hibi section navigation

## Purpose

Define how users navigate Hibi's sections, switch spaces, and access space and account actions in the Android app.

## Requirements

### Requirement: Hibi opens a section without a technical home

After sign-in Hibi SHALL open a section rather than a separate dashboard when it has an active space. Tasks, Notes and Alarms SHALL have distinguishable previews that say the feature is not available yet. Shopping SHALL have a distinguishable preview in builds that do not include `hibi-shared-shopping`; builds that include it SHALL show the shared Shopping flow instead. Users SHALL be able to navigate by tapping a visible Sections control and a labeled destination; the gesture SHALL NOT be required.

#### Scenario: A user selects Notes from another section

- **WHEN** the user opens Sections and taps the Notes icon or its visible label
- **THEN** Hibi SHALL display the Notes preview and retain the active space

### Requirement: Active space and destination are independent

The top-left selector SHALL allow switching among verified memberships without changing sections. With an active membership, Hibi SHALL center the section heading between Spaces and Account, with the active space name shown once in smaller type above it and no duplicate label under the selector. Users without spaces SHALL be able to create a space or accept an invitation. Hibi SHALL restore the last section and only restore a stored space if the current account is still a member. Another account SHALL NOT inherit the previous account's destination.

#### Scenario: A stored membership is no longer valid

- **WHEN** Hibi starts and the current account no longer belongs to the previously selected space
- **THEN** Hibi SHALL NOT open the previous space and SHALL let the user select an eligible space or start without one

#### Scenario: A user changes space while in Notes

- **WHEN** a user selects a different current membership while Notes is open
- **THEN** Hibi SHALL remain in Notes and display the new space as the active context

### Requirement: Space actions open in place

The Spaces selector SHALL expose creation, invitation acceptance, and actions for the current active space without a separate management screen. Memberships SHALL remain directly selectable. Opening a space action SHALL present a centered dialog without resetting the current section or its content. Sharing, revoking and leaving SHALL apply only to the currently verified space; closing an invitation dialog SHALL clear any issued code from the interface.

#### Scenario: Cancel a space action while working in a section

- **WHEN** the user opens a space dialog from the Spaces selector and closes it without changing their membership
- **THEN** the same space and section SHALL remain visible with their prior content state

### Requirement: Corner selectors share a rotating wheel and tap alternative

Spaces, Account and Shopping Actions SHALL use a rotating quarter-circle selector at their respective corners when the available view allows it. Sections SHALL use a semicircular selector centered on its handle at the bottom center with the same interaction and thin track. The first item in list order SHALL start at the top right of Spaces, top left of Account, and bottom left of Sections and Shopping Actions in left-to-right layouts, with mirrored placement in right-to-left layouts. Neighboring items SHALL be spaced by a fixed angular increment, regardless of the item count. Dragging SHALL rotate the wheel even when all items fit, including a single item, and SHALL NOT activate an item. A visible, accessible tap path SHALL expose any items outside the visible arc. Android SHALL NOT show Diagnostics or a server-time action; Account SHALL offer Theme and Sign out.

#### Scenario: Account rotates without signing out

- **WHEN** a user opens Account and drags its wheel
- **THEN** the items SHALL move with the wheel, and releasing the drag SHALL leave the session signed in; the user can still sign out by deliberately tapping Sign out

#### Scenario: An overflowing wheel wraps in either direction

- **WHEN** a six-item wheel shows items 1 through 4 and the user moves it one step forward or backward
- **THEN** the outgoing edge item SHALL fade out and its replacement SHALL fade in; the wheel SHALL settle on 2 through 5 when moving forward, or 6 followed by 1 through 3 when moving backward. No more than four items SHALL be visible, and partially faded items SHALL NOT accept selection.

#### Scenario: A user reaches an overflow item without dragging

- **WHEN** a selector has more items than fit on its arc and a user chooses its tap alternative
- **THEN** the user SHALL be able to find and activate any overflow item by tapping

### Requirement: Android offers an installation-local appearance setting

Android SHALL allow the user to choose Terra or Forest through Theme in Account. Terra SHALL be the default when no supported selection is stored. The selected palette SHALL apply to Hibi's native screens without resetting the current space or section, and SHALL follow Android's light or dark mode. The selection SHALL persist on that installation without synchronization or dependence on a Hibi account.

#### Scenario: A user previews a theme and returns to the same section

- **WHEN** a user chooses Forest and closes the theme dialog
- **THEN** the same section and space SHALL remain visible using Forest, and reopening the app on that installation SHALL keep Forest

### Requirement: Selectors dismiss consistently and adapt to constrained views

The selector handle and its Close target SHALL stay at the same position while open and during wheel rotation. Close, an outside tap, and Android Back SHALL dismiss the open selector without selecting an item, signing out, or changing the active section or space. When available dimensions or increased font scale prevent the wheel from fitting its labeled tap targets, Hibi SHALL offer the same actions in a compact, scrollable list instead.

#### Scenario: A user dismisses an open wheel

- **WHEN** the user taps Close, taps outside the selector, or presses Android Back after opening or rotating the wheel
- **THEN** Hibi SHALL close the selector and leave the active section, active space, and account session unchanged

#### Scenario: A large font or small view cannot fit the wheel

- **WHEN** the available view or font scale makes the selector's wheel unusable
- **THEN** Hibi SHALL offer the same labeled actions through a scrollable list and retain Close, outside-tap and Android Back dismissal
