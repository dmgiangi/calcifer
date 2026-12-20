# Spec Delta

## MODIFIED Requirements

### Requirement: Removing shopping items preserves a private atomic audit trail

Direct removal and removal caused by cart deletion SHALL archive each full item and its creation audit and catalog context, retaining the original item, cart, and space IDs. The archive SHALL record the authenticated remover's account ID, server-assigned removal time, and whether the item or parent cart was removed. Archival and removal from active shopping SHALL succeed or fail together. Catalog changes SHALL NOT rewrite saved context. The archive SHALL survive ordinary deletion of the original cart, SHALL NOT appear in cart responses or public endpoints, and SHALL be subject to the approved operator-only access and retention policy. Account deletion SHALL permanently erase archived payloads authored by that account; an archive of another author's item SHALL NOT be erased just because the deleted account removed it. When a space loses its last active member, by voluntary leave or account deletion, all its carts, items, cart positions and archive rows SHALL be permanently deleted together with the space. This purge SHALL NOT create archive rows or affect the common product catalog.

#### Scenario: A member deletes a cart created by someone else
- **WHEN** an active member deletes a cart containing items created by other members
- **THEN** every removed item SHALL retain its original creator and payload in the archive, with the deleting member and cart deletion recorded as the removal actor and cause

#### Scenario: Archiving a directly removed item fails
- **WHEN** the backend cannot persist the archive record during a direct item removal
- **THEN** the operation SHALL fail without removing the active item

#### Scenario: Shopping is refreshed after removal
- **WHEN** an active space member refreshes Shopping after deleting an item or cart
- **THEN** the removed item SHALL not appear in the active list, and its archived record SHALL not be returned

#### Scenario: Archived items are affected by account deletion
- **WHEN** the deleted account authored a row archived from a space that still has active members and also removed a different row authored by another member
- **THEN** the former archived payload SHALL be erased and the latter SHALL remain private with at most the minimal historical removal reference for the deleted account

#### Scenario: The last active membership in a space ends
- **WHEN** the last member leaves voluntarily or deletes their account
- **THEN** no live Shopping rows, cart positions or private archive rows for that space SHALL remain, and unrelated Shopping data SHALL be unchanged

### Requirement: Shared shopping responses expose a verified product selection

Item creation and cart reads for authorized space members SHALL include the optional `catalogProductId` when the saved item was explicitly selected from the catalog and the backend verified its ID against the draft revision and confirmed name. The association SHALL come from the stored resolved ID. The response SHALL omit `catalogProductId` for manual items and unverified or legacy selections. It SHALL preserve the existing confirmed name, quantity, note and access rules during normal Shopping operations. For a row authored by a deleted account in a space with remaining members, account deletion SHALL erase notes and free-text quantities and replace unverified names with a neutral label rather than infer that arbitrary text is anonymous. Proven non-personal catalog names and structured quantities SHALL remain available. Other members' rows in those spaces SHALL remain unchanged.

#### Scenario: A verified selection is returned after a refresh
- **WHEN** an authorized member creates an item from a verified catalog selection and another member later refreshes the same cart
- **THEN** both responses SHALL return the same optional product ID and the original confirmed text

#### Scenario: Manual input happens to match a catalog name
- **WHEN** a manually entered name resolves to a product for audit purposes
- **THEN** its item response SHALL omit `catalogProductId` and retain the manually confirmed text

#### Scenario: Claimed selection is inconsistent or unverifiable
- **WHEN** the reported selection conflicts with the confirmed name or its draft revision cannot be verified
- **THEN** the response SHALL omit `catalogProductId` and otherwise follow the existing save and read contract

#### Scenario: A deleted member contributed to an active shared list
- **WHEN** a remaining member opens a list containing both a verified catalog selection and a free-text item authored by the deleted account
- **THEN** the rows SHALL remain usable, but the deleted author's notes and free-text quantities SHALL not be returned, the unverified name SHALL be replaced, and the deleted author's raw text SHALL NOT survive in audit metadata for those live rows
