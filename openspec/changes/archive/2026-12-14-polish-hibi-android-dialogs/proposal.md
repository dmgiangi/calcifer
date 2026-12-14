# Proposal

## Why

Hibi's Android dialogs still use square surfaces, and Shopping suggestion tiles have stronger text and icon contrast than needed. The rounded dialog mockup gives us a reference for softening Hibi-owned dialogs, and the cart mockup aligns saved items consistently whether or not they have a catalog icon.

## What Changes

- Apply the same modest rounding to Hibi-owned dialogs, including Shopping, space actions, Theme and Language. Round the fields and buttons inside those dialogs as well.
- Add one soft shadow below the dialog surface, not separate shadows on fields or buttons.
- Reduce emphasis on tonal buttons by using a softer foreground from the active palette for text and icons. Keep primary and destructive colors unchanged, and preserve readable contrast and visible focus and press feedback.
- Preserve the Shopping suggestion grid, its large centered icons, and existing dialog behavior.
- Inset cart header icons from the leading edge as shown in the mockup. Give saved cart items a fixed leading column for catalog icons and the neutral bullet fallback. Align primary names, original names and notes in the text column, keep quantities at the trailing edge, and add no dividers between items.
- Make a right swipe the only way to start deletion. Both carts and items show a drag preview and “Release to delete” at the threshold. Releasing opens confirmation for carts and deletes individual items without a dialog. Preserve cart expansion and vertical scroll.
- Let members hold and drag a cart to reorder it, saving the result per account and space. Preselect the first cart in Add item, and start existing lists in oldest-first order when no preference is saved.
- Publish and deploy the Hibi backend to `calcifer-cloud`, including the additive cart-order migration. Starting an explicit apply of this change opens the owner's release window; planning edits alone do not start release.
- Build a signed owner APK from the final Android changes and record the exact APK. Record earlier in-place installs on the Samsung Galaxy A54 separately from final emulator verification; the owner waived further phone checks before archiving.
- Leave the wheel layout, browser windows, Android-owned dialogs and all other full-screen content outside this change.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `hibi-section-navigation`: Defines the shared appearance of Hibi-owned Android dialogs and the accessible treatment of their tonal buttons.
- `hibi-shared-shopping`: Defines the alignment and presentation of icons, names, notes and quantities in saved cart rows.

## Impact

Hibi Android's shared dialog, field and button styling, Shopping suggestion tiles and cart rows, and their visual and interaction checks. Add English and Italian reorder labels. The authenticated Shopping API and PostgreSQL gain a personal cart-order preference; the cart-list response shape is unchanged. The release updates the Hibi backend image in the active `calcifer-cloud` overlay. No Home cluster or palette changes.
