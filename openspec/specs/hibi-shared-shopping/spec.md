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

Shopping SHALL expose an Actions control separate from Sections, offering only **New cart** and **Add item**. The Add item dialog SHALL show the destination and let the user select a cart without leaving the form. It SHALL preselect the open cart, or require an explicit selection if none is open. It SHALL not automatically retarget an item when a selected cart is no longer available. Long press on a cart or item SHALL open a removal menu, not immediately delete it. The same context action SHALL be accessible without long press, and deleting an entire cart SHALL require explicit confirmation that includes its contents.

#### Scenario: Add from the open cart
- **WHEN** a member opens the Actions wheel and chooses Add item while a cart is expanded
- **THEN** the app SHALL identify that cart as the initial destination

#### Scenario: Change the destination before adding an item
- **WHEN** a member selects a different cart in the Add item dialog after entering item details
- **THEN** the app SHALL retain the draft, submit only to the selected cart, and leave the accordion expansion unchanged

#### Scenario: Long press a cart
- **WHEN** a member long-presses a cart header
- **THEN** the cart SHALL not be deleted until the member chooses removal and confirms the consequences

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

Shopping SHALL omit the persistent Refresh carts control and the instruction to touch and hold a cart or item. Refresh SHALL remain available through the shared refresh behavior, and cart and item menus SHALL remain accessible by long press or its existing alternative without making a destructive action immediate.

#### Scenario: A user opens item options without the instruction
- **WHEN** the user long-presses an item or invokes its accessible context action
- **THEN** Hibi SHALL open the item options without modifying the item until the user chooses an action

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
