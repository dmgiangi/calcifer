# Spec Delta

## ADDED Requirements

### Requirement: Hibi-owned Android dialogs share subtly rounded surfaces

Hibi-owned Android dialogs SHALL use a 10 dp surface corner radius and a single soft shadow below the surface. Fields and buttons inside these dialogs SHALL use a 6 dp radius for their visible bounds, including pressed and focused outlines, without individual shadows. The treatment SHALL follow the active palette in light and dark modes and SHALL NOT change the dialog's layout, hit targets, scrolling, dismissal or focus behavior. It SHALL NOT change wheel selectors or Android-owned surfaces.

#### Scenario: A user opens dialogs from different sections
- **WHEN** the user opens a Shopping dialog, a space action, Theme or Language in either appearance mode
- **THEN** each Hibi dialog SHALL show the same rounded surface and single shadow, with rounded controls that have no individual shadows

#### Scenario: A dialog is constrained by a small window or the keyboard
- **WHEN** a dialog cannot display all its content at once because of the available window height, the keyboard or a larger font scale
- **THEN** previously reachable fields and actions SHALL remain reachable, with the same touch targets and dismissal behavior

### Requirement: Tonal dialog buttons use softer readable foregrounds

Android SHALL use a lower-emphasis foreground from the active palette for enabled tonal dialog buttons, including Shopping suggestion tiles, while retaining their tinted background. Text SHALL meet at least 4.5:1 contrast in every enabled state, and meaningful icons and focus indicators SHALL meet at least 3:1 against their adjacent surfaces. Pressed and focused states SHALL remain visibly distinguishable, and disabled buttons SHALL remain distinguishable and non-interactive. Primary and destructive action colors SHALL remain unchanged.

#### Scenario: A user views or presses a suggestion tile
- **WHEN** the user views, presses or focuses an enabled suggestion tile in any Hibi palette and appearance mode
- **THEN** the centered icon and single-line label SHALL remain legible on the tile, visibly indicate interaction when applicable, and preserve the existing grid and selection behavior
