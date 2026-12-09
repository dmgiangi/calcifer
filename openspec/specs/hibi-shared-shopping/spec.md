# Hibi shared shopping

## Purpose

Let members of a Hibi space share shopping carts and organize purchases without navigating away from the list of carts.

## Requirements

### Requirement: Shopping data belongs to a shared space

Active space members SHALL be able to list, create and delete named carts and their named items. Items SHALL support optional quantity and note text. Cart deletion SHALL also delete that cart's items. A non-member or former member SHALL NOT read or change shopping data, and IDs from other spaces SHALL NOT transfer access.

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

In Shopping, Android SHALL show no decorative rule beneath the shared section title, below the **Carts** heading, between product rows, or beneath closed carts. Only the expanded cart header SHALL have a short rule below it. Android SHALL center the **Carts** heading without a trailing cart count. The visible space name, section title, progress pill (when fully shown), and **Carts** heading SHALL have approximately equal optical gaps of about 8 dp at normal font scale and SHALL remain legible without overlap at large font scales. Product rows SHALL have a slight additional start inset and small decorative bullets, with quantities at the trailing edge. The bullets SHALL NOT be checkboxes or accessibility targets. The product rows SHALL stay readable with wrapping text and large font settings.

#### Scenario: One cart is expanded and another is closed
- **WHEN** Shopping shows one cart open next to one or more closed carts
- **THEN** the only list divider SHALL be the rule below the open header, and its product rows SHALL use the inset and decorative bullets without additional rules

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
