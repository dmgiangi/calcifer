# Hibi shared shopping

## Purpose

Let members of a Hibi space share shopping carts and organize purchases without navigating away from the list of carts.

## Requirements

### Requirement: Shopping data belongs to a shared space

Active space members SHALL be able to list, create and delete named carts and their named items. Items SHALL support optional quantity and note text. Cart deletion SHALL also remove that cart's items from active shopping and SHALL archive them as required by the shopping removal audit. A non-member or former member SHALL NOT read or change shopping data, and IDs from other spaces SHALL NOT transfer access.

#### Scenario: Two space members use one cart
- **WHEN** one member creates a cart and adds an item and another member refreshes Shopping for the same space
- **THEN** the other member SHALL see the same cart and item and SHALL be able to remove either

#### Scenario: A request addresses another space's cart
- **WHEN** a user targets a cart outside the requested space or no longer belongs to its space
- **THEN** the API SHALL refuse the operation without revealing that cart's data

### Requirement: Shopping opens one cart inline

Shopping SHALL show all carts in one scrollable list with an accessible expand and collapse control on each header. At most one cart SHALL be expanded; switching to another cart SHALL collapse the previous one. Switching or losing the active space or session SHALL clear the previous space's expansion, content and pending actions.

#### Scenario: One cart is already open
- **WHEN** a member taps the header of a different cart
- **THEN** that cart SHALL expand in the same list and the first SHALL collapse without navigating to another page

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

### Requirement: Shopping uses visual grouping instead of row separators

In Shopping, Android SHALL show no decorative rule beneath the shared section title, below the **Carts** heading, between product rows, or beneath closed carts. Only the expanded cart header SHALL have a short rule below it. Android SHALL center the **Carts** heading without a trailing cart count. The visible space name, section title, progress pill (when fully shown), and **Carts** heading SHALL have approximately equal optical gaps of about 8 dp at normal font scale and SHALL remain legible without overlap at large font scales. Product rows SHALL have a slight additional start inset and show a small decorative bullet or a catalog icon when available for a verified selection, with quantities at the trailing edge. The bullet and icon SHALL be decorative and SHALL NOT act as checkboxes or accessibility targets. The product rows SHALL stay readable with wrapping text and large font settings.

#### Scenario: One cart is expanded and another is closed
- **WHEN** Shopping shows one cart open next to one or more closed carts
- **THEN** the only list divider SHALL be the rule below the open header, and its product rows SHALL use the inset and a decorative bullet or available catalog icon without additional rules

#### Scenario: Shopping feedback appears above the cart heading
- **WHEN** the Shopping progress pill is fully shown with the **Carts** heading in view
- **THEN** the centered stack of space name, section title, progress pill, and **Carts** SHALL keep balanced spacing, with no cart count beside **Carts**

#### Scenario: Shopping is not showing progress
- **WHEN** the progress pill is absent and the **Carts** heading is in view
- **THEN** **Carts** SHALL follow the section title using the same spacing rhythm, without reserving room for the pill

### Requirement: Shopping does not repeat controls or instructions in the cart list

Shopping SHALL omit the persistent Refresh carts control and the instruction to touch and hold a cart or item. Refresh SHALL remain available through the shared refresh behavior. Taps, long presses, short drags, left swipes and vertical gestures SHALL NOT initiate deletion or open a removal menu or confirmation. Tapping a cart header SHALL still expand or collapse its cart.

#### Scenario: A user opens item options without the instruction
- **WHEN** the user taps or long-presses an item instead of swiping right
- **THEN** Hibi SHALL NOT open the former item options or send a deletion request

#### Scenario: A user expands or scrolls the cart list
- **WHEN** the user taps a cart header, scrolls or pulls to refresh over a row
- **THEN** Hibi SHALL preserve expansion, scrolling and refresh behavior without showing a deletion confirmation

### Requirement: New shopping items preserve creation audit and catalog context

A newly saved item SHALL retain the server-assigned creation timestamp and the authenticated account ID without trusting an actor or timestamp supplied by the client. Existing creation timestamps SHALL be preserved and unknown legacy authors SHALL NOT be fabricated. A client SHALL be able to report the manifest revision it used and the input origin for product and quantity. The backend SHALL retain independently valid revision information and record product and quantity availability at save time according to the catalog audit contract. Client-reported selection and verified availability SHALL remain distinct. Unknown revisions, ambiguous inputs, and non-applicable quantities SHALL NOT be recorded as absent; a known server revision does not by itself make an unknown draft comparable. The metadata SHALL NOT replace confirmed text or change acceptance or response semantics for existing clients.

#### Scenario: The backend already offers a product the client did not see
- **WHEN** a client saves an item using revision 42 and the latest compatible revision 45 has the product that was absent in revision 42
- **THEN** the stored context SHALL record both revisions and their different product availability without changing the confirmed item text

#### Scenario: A preset was typed rather than selected
- **WHEN** a client reports manual quantity entry and the submitted quantity unambiguously matches a preset
- **THEN** the audit context SHALL record manual entry and preset availability separately

#### Scenario: Context is missing or cannot be verified
- **WHEN** a compatible legacy client omits catalog context or the backend does not recognize a reported revision
- **THEN** a valid item SHALL still be saved and comparisons without a known basis SHALL be recorded as unknown, not absent

### Requirement: Removing shopping items preserves a private atomic audit trail

Direct removal and removal caused by cart deletion SHALL archive each full item and its creation audit and catalog context, retaining the original item, cart, and space IDs. The archive SHALL record the authenticated remover's account ID, server-assigned removal time, and whether the item or parent cart was removed. Archival and removal from active shopping SHALL succeed or fail together. Catalog changes SHALL NOT rewrite saved context. The archive SHALL survive deletion of the original cart, SHALL NOT appear in cart responses or public endpoints, and SHALL be subject to the approved operator-only access and retention policy.

#### Scenario: A member deletes a cart created by someone else
- **WHEN** an active member deletes a cart containing items created by other members
- **THEN** every removed item SHALL retain its original creator and payload in the archive, with the deleting member and cart deletion recorded as the removal actor and cause

#### Scenario: Archiving a directly removed item fails
- **WHEN** the backend cannot persist the archive record during a direct item removal
- **THEN** the operation SHALL fail without removing the active item

#### Scenario: Shopping is refreshed after removal
- **WHEN** an active space member refreshes Shopping after deleting an item or cart
- **THEN** the removed item SHALL not appear in the active list, and its archived record SHALL not be returned

### Requirement: Shared shopping responses expose a verified product selection

Item creation and cart reads for authorized space members SHALL include the optional `catalogProductId` when the saved item was explicitly selected from the catalog and the backend verified its ID against the draft revision and confirmed name. The association SHALL come from the stored resolved ID. The response SHALL omit `catalogProductId` for manual items and unverified or legacy selections. It SHALL preserve the existing confirmed name, quantity, note and access rules.

#### Scenario: A verified selection is returned after a refresh
- **WHEN** an authorized member creates an item from a verified catalog selection and another member later refreshes the same cart
- **THEN** both responses SHALL return the same optional product ID and the original confirmed text

#### Scenario: Manual input happens to match a catalog name
- **WHEN** a manually entered name resolves to a product for audit purposes
- **THEN** its item response SHALL omit `catalogProductId` and retain the manually confirmed text

#### Scenario: Claimed selection is inconsistent or unverifiable
- **WHEN** the reported selection conflicts with the confirmed name or its draft revision cannot be verified
- **THEN** the response SHALL omit `catalogProductId` and otherwise follow the existing save and read contract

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
