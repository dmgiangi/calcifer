# Spec Delta

## ADDED Requirements

### Requirement: Shopping uses visual grouping instead of row separators

In Shopping, Android SHALL show no decorative rule beneath the shared section title, below the cart count heading, between product rows, or beneath closed carts. Only the expanded cart header SHALL have a short rule below it. Product rows SHALL have a slight additional start inset and small decorative bullets, with quantities at the trailing edge. The bullets SHALL NOT be checkboxes or accessibility targets. The product rows SHALL stay readable with wrapping text and large font settings.

#### Scenario: One cart is expanded and another is closed
- **WHEN** Shopping shows one cart open next to one or more closed carts
- **THEN** the only list divider SHALL be the rule below the open header, and its product rows SHALL use the inset and decorative bullets without additional rules

### Requirement: Shopping does not repeat controls or instructions in the cart list

Shopping SHALL omit the persistent Refresh carts control and the instruction to touch and hold a cart or item. Refresh SHALL remain available through the shared refresh behavior, and cart and item menus SHALL remain accessible by long press or its existing alternative without making a destructive action immediate.

#### Scenario: A user opens item options without the instruction
- **WHEN** the user long-presses an item or invokes its accessible context action
- **THEN** Hibi SHALL open the item options without modifying the item until the user chooses an action
