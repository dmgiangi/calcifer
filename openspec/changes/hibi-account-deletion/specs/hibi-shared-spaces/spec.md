# Spec Delta

## RENAMED Requirements

- FROM: `### Requirement: Leaving preserves membership history and can leave a space orphaned`
- TO: `### Requirement: Leaving preserves membership history while the space has active members`

## MODIFIED Requirements

### Requirement: A space is created with an equal member role

An authenticated Hibi account SHALL be able to create a named space and list spaces in which it has an active membership. Creation of the space and its first membership SHALL be atomic. A space SHALL have an identity independent of its creator. All active members SHALL have the same space permissions, including managing pending invitations and leaving voluntarily; the creator SHALL have no exclusive privileges. No member SHALL be able to expel another member or directly delete a space. The end of its last active membership SHALL trigger automatic deletion.

#### Scenario: Space creation makes it visible to the creator only
- **WHEN** an account creates a named space and a separate eligible non-member lists their spaces
- **THEN** the creator SHALL see the space and the other account SHALL NOT see it

#### Scenario: An invited member has the same rights as the creator
- **WHEN** an invited account joins a space
- **THEN** both accounts SHALL be able to see the space, create invitations, and revoke pending invitations on the same terms

### Requirement: Leaving preserves membership history while the space has active members

Any active member SHALL be able to leave, including the last. While a space has active members, Hibi SHALL preserve each membership period with its account reference, join time, and, once ended, leave time, even across repeated joins and departures by the same account. At most one period for an account and space SHALL be active at a time. Ended periods SHALL NOT grant access. When its last active membership ends, whether by voluntary leave or account deletion, Hibi SHALL atomically delete the space and all child data, including current and ended memberships, all invitations, carts, items, personal cart positions, and the private Shopping archive for that space. The deletion SHALL NOT remove other accounts, other spaces, or the common product catalog. Account deletion SHALL revoke the account's pending invitations in spaces that remain active, and remaining members SHALL retain their permissions. Concurrent joins and departures SHALL be serialized for the space so that an accepted invitation cannot recreate a deleted space.

#### Scenario: A member leaves while someone else remains
- **WHEN** a member chooses to leave while another member remains
- **THEN** the departing account SHALL lose access, its membership period SHALL retain its account reference and join and leave times, and the remaining member SHALL keep full permissions even if the creator left

#### Scenario: The last member leaves
- **WHEN** the last active membership ends through voluntary leave, account deletion or concurrent departures
- **THEN** the space and all its child records SHALL be gone when the departure commits, all old invitation codes SHALL be unusable, and unrelated accounts and spaces SHALL be unchanged

#### Scenario: A member repeatedly leaves and rejoins a space
- **WHEN** an account leaves, accepts a new invitation, and repeats this cycle while the space still has other active members
- **THEN** Hibi SHALL retain a distinct period for every join, with its own join and leave times, without overwriting any earlier period

#### Scenario: An account is deleted while another member remains
- **WHEN** one member deletes their Hibi account while another still belongs to a space
- **THEN** the deleted account's membership SHALL end, its pending invitations SHALL be unusable, and the remaining member SHALL retain their access, space label and eligible shared content
