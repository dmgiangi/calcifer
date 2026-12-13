# Spec Delta

## ADDED Requirements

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

## MODIFIED Requirements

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
