# Spec Delta

## MODIFIED Requirements

### Requirement: Shopping actions name their target

Shopping SHALL expose an Actions control separate from Sections, offering only **New cart** and **Add item**. The Add item dialog SHALL show the destination and let the user select a cart without leaving the form. It SHALL preselect the first cart in the user's saved order, regardless of which cart is expanded. If the space has no carts, it SHALL prevent submission. It SHALL not automatically retarget an item when a selected cart is no longer available. A deliberate horizontal swipe to the right on a cart or item row SHALL be the only way to initiate deletion. Swiping a cart SHALL open a confirmation naming the cart and explaining the consequences for its contents. Opening or dismissing the cart confirmation SHALL NOT delete anything. Swiping an item SHALL send its deletion request on release without opening a confirmation.

#### Scenario: Add from the open cart
- **WHEN** a member opens the Actions wheel and chooses Add item with a cart expanded or all carts closed
- **THEN** the app SHALL preselect the first cart in the user's order, regardless of which cart is expanded

#### Scenario: Change the destination before adding an item
- **WHEN** a member selects a different cart in the Add item dialog after entering item details
- **THEN** the app SHALL retain the draft, submit only to the selected cart, and leave the accordion expansion unchanged

#### Scenario: Preview or cancel a cart removal before release
- **WHEN** a member drags a cart header to the right
- **THEN** the header SHALL move by a bounded distance and show a subtle tint and a localized hint; at the threshold it SHALL show a trash icon and the same localized “Release to delete” hint as item rows; showing the hint SHALL NOT open confirmation or send a request
- **AND** reversing below the threshold SHALL disarm the swipe; releasing below the threshold or cancelling the gesture SHALL return the header without opening confirmation

#### Scenario: Swipe right on a cart
- **WHEN** a member releases a deliberate right swipe on a cart header at or above the threshold
- **THEN** Hibi SHALL open the named cart deletion confirmation without sending a deletion request until the member confirms

#### Scenario: Swipe right on an item
- **WHEN** a member completes a deliberate swipe to the right on an item row
- **THEN** Hibi SHALL send a deletion request for that item on release, show no confirmation, and remove the row after the request succeeds

#### Scenario: Preview or cancel an item removal before release
- **WHEN** a member drags an item row to the right
- **THEN** the row SHALL move with the finger by a bounded distance and show a subtle tint and a localized hint, and at the deletion threshold SHALL show a trash icon and a localized release-to-delete hint without sending a request
- **AND** if the member moves back below the threshold before release or the gesture is cancelled, deletion SHALL be disarmed; the row SHALL return to its normal position and appearance without a request if the gesture ends below the threshold or is cancelled

#### Scenario: Long press a cart
- **WHEN** a member long-presses a cart header
- **THEN** Hibi SHALL NOT open a removal menu or deletion confirmation

#### Scenario: Open Shopping Actions
- **WHEN** a member opens Shopping Actions
- **THEN** the only commands SHALL be **New cart** and **Add item**

### Requirement: Shopping does not repeat controls or instructions in the cart list

Shopping SHALL omit the persistent Refresh carts control and the instruction to touch and hold a cart or item. Refresh SHALL remain available through the shared refresh behavior. Taps, long presses, short drags, left swipes and vertical gestures SHALL NOT initiate deletion or open a removal menu or confirmation. Tapping a cart header SHALL still expand or collapse its cart.

#### Scenario: A user opens item options without the instruction
- **WHEN** the user taps or long-presses an item instead of swiping right
- **THEN** Hibi SHALL NOT open the former item options or send a deletion request

#### Scenario: A user expands or scrolls the cart list
- **WHEN** the user taps a cart header, scrolls or pulls to refresh over a row
- **THEN** Hibi SHALL preserve expansion, scrolling and refresh behavior without showing a deletion confirmation

## ADDED Requirements

### Requirement: Members can persist a personal cart order per space

Android SHALL let the user hold and drag a cart header vertically to change its position, with a visible indication of the proposed position and accessible actions to move it by one position. A normal tap SHALL still toggle expansion, a quick vertical swipe SHALL still scroll, and a right swipe without the hold SHALL remain the deletion gesture. The backend SHALL save the order for the authenticated account in that space without changing other members' orders. Only active members SHALL read or change their order, and a move SHALL only reference carts in that space. Without a preference, the backend SHALL return carts oldest first with a stable tie-breaker. Newly created carts SHALL appear after explicitly ordered carts, and removed carts SHALL no longer be returned or selected.

#### Scenario: Two members order the same carts differently
- **WHEN** one member holds and moves a cart above another, then reloads Shopping or opens it on another device
- **THEN** the new order SHALL be preserved for that member, and a different member SHALL still see their own order or the oldest-first default

#### Scenario: Existing or newly created carts have no saved positions
- **WHEN** a member has never reordered a space or another member adds a cart
- **THEN** carts without positions SHALL sort oldest first after any explicitly ordered carts, without requiring a data backfill

#### Scenario: A cart is removed after being made first
- **WHEN** the first cart is removed and a member subsequently opens a new Add item draft
- **THEN** the next cart SHALL become the default, without redirecting an already open draft to that cart

### Requirement: Cart header icons have room at the leading edge

Android SHALL inset the cart icon by 6 dp from the leading edge of every cart header. The expanded header's rule SHALL start at the same horizontal position as the cart title, and closed headers SHALL remain without a rule.

#### Scenario: One cart is expanded and another is closed
- **WHEN** both headers are visible in the Shopping list
- **THEN** both icon backgrounds SHALL have the same leading gap and the expanded header rule SHALL align with its title

### Requirement: Saved Shopping items share a common row alignment

Android SHALL reserve a fixed-width leading marker slot in each saved cart row, whether or not a catalog icon is available. A row with an available verified catalog icon SHALL display that icon, and a row without one SHALL display a neutral bullet centered in the same slot. Markers SHALL remain decorative and SHALL NOT be separate accessibility targets or actions. The primary name, optional original name and note SHALL align in the text column, with the quantity at the trailing edge. Item text SHALL remain readable when wrapping at large font sizes or narrow widths. The list SHALL NOT show dividers between items or change the saved text, quantities or notes.

#### Scenario: A cart contains items with and without catalog icons
- **WHEN** an expanded cart includes a verified item with a catalog icon and another item without an icon
- **THEN** the icon and bullet SHALL occupy the same leading slot, both names SHALL begin at the same horizontal position, and quantities SHALL stay aligned at the trailing edge without row dividers

#### Scenario: A saved row has supporting text in a narrow view
- **WHEN** a saved item shows an original name or note in a narrow view or with large fonts
- **THEN** the supporting text SHALL wrap beneath the primary name without colliding with the marker or quantity, and a completed right swipe anywhere on the row SHALL still delete that item without confirmation
