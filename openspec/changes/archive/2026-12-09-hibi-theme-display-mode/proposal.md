# Proposal

## Why

This change added an app-only display mode override for Hibi and Hibi Design. Extend it with a palette for every planet in the Solar System, plus the Sun and Moon, while keeping the current palettes and making Mode easy to find in the longer picker.

## What Changes

- Keep Terra as the unchanged Earth palette and default, and keep Forest (Bosco). Add distinct Sun, Mercury, Venus, Moon, Mars, Jupiter, Saturn, Uranus, and Neptune palettes, each with light and dark variants. Pluto is out of scope.
- Keep the independent Mode radio group (Follow system, Light, Dark) and move it above Palette in the same scrollable Account → Theme popup.
- Reuse immediate in-place preview and independent installation-local persistence, without changing the device or discarding navigation state.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `hibi-section-navigation`: Extend the existing installation-local appearance setting with a display mode override and Solar System palettes.

## Impact

Hibi Android appearance storage, palette definitions, shared Compose dialog and system bars, shared English and Italian catalogs (revision 4, superseding revision 3 in the installed APK), the Android README, and contrast and Compose tests. No backend deployment or new dependency.
