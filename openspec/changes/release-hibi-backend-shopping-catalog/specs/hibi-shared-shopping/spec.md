# Hibi shared shopping audit and catalog provenance

## MODIFIED Requirements

### Requirement: Shopping data belongs to a shared space

Active space members SHALL be able to list, create and delete named carts and their named items. Items SHALL support optional quantity and note text. Cart deletion SHALL also remove that cart's items from active shopping and SHALL archive them as required by the shopping removal audit. A non-member or former member SHALL NOT read or change shopping data, and IDs from other spaces SHALL NOT transfer access.

#### Scenario: Two space members use one cart
- **WHEN** one member creates a cart and adds an item and another member refreshes Shopping for the same space
- **THEN** the other member SHALL see the same cart and item and SHALL be able to remove either

#### Scenario: A request addresses another space's cart
- **WHEN** a user targets a cart outside the requested space or no longer belongs to its space
- **THEN** the API SHALL refuse the operation without revealing that cart's data

## ADDED Requirements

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
