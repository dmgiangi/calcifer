# Spec Delta

## MODIFIED Requirements

### Requirement: Corner selectors share a rotating wheel and tap alternative

Spaces, Account and Shopping Actions SHALL use a rotating quarter-circle selector at their respective corners when the available view allows it. Sections SHALL use a semicircular selector centered on its handle at the bottom center with the same interaction and thin track. The first item in list order SHALL start at the top right of Spaces, top left of Account, and bottom left of Sections and Shopping Actions in left-to-right layouts, with mirrored placement in right-to-left layouts. Neighboring items SHALL be spaced by a fixed angular increment, regardless of the item count. Dragging SHALL rotate the wheel even when all items fit, including a single item, and SHALL NOT activate an item. A visible, accessible tap path SHALL expose any items outside the visible arc. Android SHALL NOT show Diagnostics or a server-time action; The signed-in Account wheel SHALL expose Theme, Language, Sign out, and Delete account in that order as actions on the same wheel. Delete account SHALL be the fourth item and SHALL directly open a native confirmation rather than another menu. The compact tap alternative SHALL expose those same actions when the wheel cannot fit.

#### Scenario: Account rotates without signing out

- **WHEN** a user opens Account and drags its wheel
- **THEN** the items SHALL move with the wheel, and releasing the drag SHALL leave the session signed in; the user can still sign out by deliberately tapping Sign out

#### Scenario: An overflowing wheel wraps in either direction

- **WHEN** a six-item wheel shows items 1 through 4 and the user moves it one step forward or backward
- **THEN** the outgoing edge item SHALL fade out and its replacement SHALL fade in; the wheel SHALL settle on 2 through 5 when moving forward, or 6 followed by 1 through 3 when moving backward. No more than four items SHALL be visible, and partially faded items SHALL NOT accept selection.

#### Scenario: A user reaches an overflow item without dragging

- **WHEN** a selector has more items than fit on its arc and a user chooses its tap alternative
- **THEN** the user SHALL be able to find and activate any overflow item by tapping

#### Scenario: An account action is available without another menu
- **WHEN** a signed-in user opens Account, including in a narrow window or at increased font scale
- **THEN** Delete account SHALL be available alongside Theme, Language and Sign out, and tapping it SHALL open confirmation directly
