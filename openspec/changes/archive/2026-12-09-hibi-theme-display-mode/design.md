# Design

## Context

Hibi Design and the signed app use the same Compose shell and Theme dialog. The implemented picker has two palettes with light and dark variants and an independent display mode override. The extension adds nine palettes without changing that appearance model.

## Goals / Non-Goals

Expose independently selected palette and mode and preview changes immediately. Keep the existing Terra (Earth) and Forest palettes. Do not add Pluto, theme the browser or widget, change Android's device-wide setting, or require any API change.

## Decisions

Reuse the `theme` and `display_mode` keys in `hibi_appearance`; do not migrate or rename existing IDs. Resolve missing or unknown palette IDs to Terra and missing or unknown mode IDs to Follow system independently. Pass both preferences through the existing Compose shell. Resolve the effective darkness once by a shared rule and use it for canvas, dialogs, status bar icons, and navigation bar icons.

### Palette definitions and registration

The registry order also defines the display order. Keep Terra and Forest definitions unchanged. Each new palette is a single `HibiTheme` object in its own Kotlin file in the same package, with a stable ID, a shared `appearance.<id>` label key, and two complete `ShellColors` values (light and dark). Do not derive IDs from localized labels or list positions.

| Stable ID | English | Italiano |
| --- | --- | --- |
| `terra` | Terra | Terra |
| `forest` | Forest | Bosco |
| `sun` | Sun | Sole |
| `mercury` | Mercury | Mercurio |
| `venus` | Venus | Venere |
| `moon` | Moon | Luna |
| `mars` | Mars | Marte |
| `jupiter` | Jupiter | Giove |
| `saturn` | Saturn | Saturno |
| `uranus` | Uranus | Urano |
| `neptune` | Neptune | Nettuno |

Use distinctive color treatments for the nine new palettes. Each variant defines all 11 tokens: `canvas`, `paper`, `ink`, `muted`, `line`, `tint`, `detail`, `solid`, `onSolid`, `danger`, and `onDanger`. Test contrast via WCAG relative luminance for every new palette in both variants, with the following minimum ratios:

| Foreground | Background | Minimum |
| --- | --- | --- |
| Each of `ink`, `muted`, `detail`, `danger` | Each of `canvas`, `paper`, `tint` | 4.5:1 |
| `onSolid` | `solid` | 4.5:1 |
| `onDanger` | `danger` | 4.5:1 |
| `line` | Each of `canvas`, `paper`, `tint` | 3:1 |

Create the skeletons before assigning one agent per new palette to populate its own file; wire the registry and UI in a separate task.

### Reusable single-choice group

Each instance represents one decision and accepts only alternatives for the same preference. The popup controls the selected value and supplies the selection callback. Exactly one option is selected per instance. The component renders the choices and reports selections; it does not persist values, change settings, or close the popup.

Each instance has the accessibility semantics of one radio group. Options are full-width selectable rows at least 48 dp high, with labels that can wrap and a visible radio indicator before the label so selection is not conveyed by color alone. A visible group title is optional: use it when it helps distinguish groups, but don't repeat the Language popup title above its only group.

### Theme and Language popups

Add the nine labels to the shared English and Italian catalogs and bump both from revision 3 (bundled in the already-installed APK) to revision 4. Keep existing labels and keys.

The existing scrollable Theme popup mounts exactly two independent instances, in this order:

1. **Mode (Modalità):** Segui il sistema / Chiara / Scura in Italian; Follow system / Light / Dark in English.
2. **Palette:** the 11 entries in registry order, starting with Terra and Forest (Bosco).

Keep one vertical scroll area in the same popup, with no nested palette scroller and no requirement to pass through palette rows to reach Mode. In compact windows or at larger font scales, every option and the existing Done (Fatto) action remain reachable by scrolling. The Theme popup applies each change immediately, stays open at the current scroll position so users can preview it, and leaves the other preference unchanged.

The Language (Lingua) popup reuses one instance with Segui il sistema (Follow system in English), English, and Italiano. Its dismiss action is Close (Chiudi); the popup also closes when the selected language preference actually changes.

## Risks / Trade-offs

Keep existing focus and dismiss behavior in the longer dialog. Verify that a palette at the bottom (Neptune) can be reached and previewed without closing or resetting the dialog, Done stays reachable, and both selections survive activity recreation independently without resetting navigation.
