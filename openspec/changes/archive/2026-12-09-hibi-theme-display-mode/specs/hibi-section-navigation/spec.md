# Spec Delta

## MODIFIED Requirements

### Requirement: Android offers an installation-local appearance setting

Android SHALL offer two independent, localized radio groups in the same scrollable Account → Theme popup, including in Hibi Design: Mode (Follow system, Light, or Dark) followed by Palette. Each group SHALL indicate its current choice. Palette SHALL offer exactly these entries in order: Terra, Forest, Sun, Mercury, Venus, Moon, Mars, Jupiter, Saturn, Uranus, Neptune. Terra SHALL remain the existing Earth palette and Forest SHALL remain unchanged. The nine new palettes SHALL be distinct and each SHALL have a stable, locale-independent ID and both a light and a dark variant. Terra and Follow system SHALL be the respective defaults when no supported selections are stored.

The app SHALL apply the effective appearance to Hibi's native screens, dialogs, and system bar icons immediately, without changing the device-wide mode or resetting the current space, section, or open cart. Changing either choice SHALL leave the other unchanged and keep the popup open for preview without resetting its scroll position. Both choices SHALL persist on that installation without synchronization or dependence on a Hibi account. In constrained views, Mode SHALL be reachable without scrolling through the palette list, and all palette rows and Done SHALL remain reachable in the same scroll area.

For both variants of every new palette, `ink`, `muted`, `detail`, and `danger` SHALL each have a contrast ratio of at least 4.5:1 against each of `canvas`, `paper`, and `tint`. The `onSolid`/`solid` and `onDanger`/`danger` pairs SHALL also reach at least 4.5:1. `line` SHALL reach at least 3:1 against each of `canvas`, `paper`, and `tint`.

#### Scenario: A user previews a theme and returns to the same section

- **WHEN** a user chooses Forest and closes the theme dialog
- **THEN** the same section and space SHALL remain visible using Forest, and reopening the app on that installation SHALL keep Forest

#### Scenario: A user chooses a mode independently of the palette

- **WHEN** a user chooses Dark or Light with Forest selected
- **THEN** Hibi SHALL render the corresponding Forest colors immediately and keep both choices after reopening the app
- **AND** choosing Follow system SHALL resume matching Android's mode without replacing Forest or changing the device setting

#### Scenario: A user selects a palette at the bottom of the Theme popup

- **GIVEN** the Theme popup is open in a constrained window and Dark is selected
- **WHEN** the user scrolls to Neptune and selects it
- **THEN** Hibi SHALL preview Neptune's dark variant immediately without closing the popup or resetting its scroll position, and Done SHALL remain reachable
- **AND** after dismissing the popup and recreating the activity, Neptune and Dark SHALL both remain selected
- **AND** changing Mode to Light SHALL keep Neptune selected and render its light variant
