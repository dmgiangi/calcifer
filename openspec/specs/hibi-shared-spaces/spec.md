# Hibi shared spaces

## Purpose

Let eligible Hibi users create and share spaces with equal permissions while the backend protects each space through its own membership records.

## Requirements

### Requirement: A space is created with an equal member role

An authenticated Hibi account SHALL be able to create a named space and list spaces in which it has an active membership. Creation of the space and its first membership SHALL be atomic. A space SHALL have an identity independent of its creator. All active members SHALL have the same space permissions, including managing pending invitations and leaving voluntarily; the creator SHALL have no exclusive privileges. No member SHALL be able to expel another member or delete the space in this version.

#### Scenario: Space creation makes it visible to the creator only
- **WHEN** an account creates a named space and a separate eligible non-member lists their spaces
- **THEN** the creator SHALL see the space and the other account SHALL NOT see it

#### Scenario: An invited member has the same rights as the creator
- **WHEN** an invited account joins a space
- **THEN** both accounts SHALL be able to see the space, create invitations, and revoke pending invitations on the same terms

### Requirement: Space names are labels and creation checks active memberships

A space SHALL have a stable identifier distinct from its name. Names SHALL NOT be globally unique. When creating a space, the API SHALL reject a name conflict if the caller is already an active member of a space with the same name, ignoring case and surrounding whitespace. The check and the creation SHALL be atomic for the caller. Unrelated spaces and past memberships SHALL NOT block creation. This check SHALL NOT block joining a distinct space by invitation.

#### Scenario: Separate accounts can create independent spaces with the same name
- **WHEN** two accounts each create a space with the same name and neither is a member of the other's space
- **THEN** both creations SHALL succeed with distinct IDs

#### Scenario: Creating a space conflicts with a current membership
- **WHEN** an account tries to create a space with the same name as one it currently belongs to, whether it created or joined it
- **THEN** the API SHALL report a name conflict without creating a space or membership, including when the names differ only by case or surrounding whitespace

#### Scenario: Two concurrent creations use the same name for the same caller
- **WHEN** one account makes concurrent requests to create spaces with matching names and has no conflicting active membership initially
- **THEN** at most one creation SHALL succeed

#### Scenario: A past membership no longer blocks creation
- **WHEN** an account no longer belongs to any active space with a given name and creates a space with that name
- **THEN** the API SHALL allow creation with a new ID without changing the former space or membership history

#### Scenario: An invitation joins a distinct space with the same name
- **WHEN** a user accepts a valid invitation to a distinct space whose name matches a current membership
- **THEN** Hibi SHALL admit the user and the app SHALL let them distinguish and select the two spaces independently

### Requirement: Leaving preserves membership history and can leave a space orphaned

Any active member SHALL be able to leave, including the last. Hibi SHALL preserve each membership period with its account reference, join time, and, once ended, leave time, even across repeated joins and departures by the same account. At most one period for an account and space SHALL be active at a time. Ended periods SHALL NOT grant access. When the last active membership ends, Hibi SHALL retain the space and history, and SHALL revoke outstanding invitations atomically with that departure. A space with no active members SHALL NOT appear in user space lists or be recoverable through a previous membership or invitation in this version.

#### Scenario: A member leaves while someone else remains
- **WHEN** a member chooses to leave while another member remains
- **THEN** the departing account SHALL lose access, its membership period SHALL retain its account reference and join and leave times, and the remaining member SHALL keep full permissions even if the creator left

#### Scenario: The last member leaves
- **WHEN** all remaining members leave, including through concurrent departures
- **THEN** Hibi SHALL retain the space with no active memberships, preserve every membership period, and make any outstanding invitations unusable without deleting the space

#### Scenario: A member repeatedly leaves and rejoins a space
- **WHEN** an account leaves, accepts a new invitation, and repeats this cycle while the space still has other active members
- **THEN** Hibi SHALL retain a distinct period for every join, with its own join and leave times, without overwriting any earlier period

### Requirement: Space invitations are single-use and require explicit acceptance

An authenticated space member SHALL be able to create, list, and revoke pending invitations for that space. A pending invitation SHALL have a finite lifetime and a single-use, unguessable share code. The code SHALL be disclosed only to the creating caller at issuance and SHALL NOT be stored in plaintext or recorded in logs or analytics. An invitation SHALL NOT enroll its recipient with Calcifer, enable them for Hibi, or grant space access before acceptance. It SHALL NOT require a recipient email or an existing Hibi account. The first eligible non-member who presents the active code and explicitly accepts SHALL receive the same membership as the creator; redeeming the invitation and creating the membership SHALL be atomic. Revoked, expired, and used codes SHALL NOT grant membership. An attempt by an existing member SHALL NOT duplicate their membership or consume a pending code.

#### Scenario: An eligible person accepts after their first sign-in
- **WHEN** an eligible Calcifer user who has never used Hibi signs in, enters a valid share code, and confirms acceptance
- **THEN** the space SHALL appear in their Hibi space list with the same permissions as the creator

#### Scenario: A code cannot bypass Hibi admission
- **WHEN** the recipient is not permitted to obtain a Hibi access token under the issuer policy
- **THEN** the code SHALL NOT grant a Hibi session, account, or space membership

#### Scenario: Redemption and revocation compete safely
- **WHEN** two eligible non-members attempt to redeem the same code concurrently, or redemption races revocation
- **THEN** at most one membership SHALL be added and a revocation committed before redemption SHALL prevent joining

#### Scenario: A code is no longer valid
- **WHEN** an eligible user submits a revoked, expired, already-used, or invalid code
- **THEN** no new membership SHALL be created and Hibi SHALL report that the invitation is unavailable

#### Scenario: An existing member enters a pending code
- **WHEN** the submitting account already belongs to the space targeted by a pending invitation
- **THEN** Hibi SHALL report the existing membership and leave the pending invitation redeemable by an eligible non-member

### Requirement: Space authorization is enforced by the backend

For each space-specific operation, except explicit acceptance with an active invitation, the backend SHALL authorize access against the requesting account's current membership. It SHALL NOT use the client UI, a guessed space ID, a global issuer role, or the scope used by the time endpoint as proof of space membership. Access and invite management by a non-member SHALL be denied without disclosing space details.

#### Scenario: An eligible non-member addresses a space directly
- **WHEN** an eligible non-member tries to open a space or manage its invitations using a known space identifier
- **THEN** the backend SHALL deny access without disclosing space data or invitation metadata

#### Scenario: A former member still has a valid access token
- **WHEN** an account that has left the space presents an access token minted before leaving
- **THEN** the backend SHALL deny actions for that space without waiting for the token to expire

### Requirement: Android exposes the shared-space flow within the existing session

Hibi on Android SHALL let a signed-in user list and create spaces, share a newly issued invite code, manage pending invitations, explicitly accept an invite, and leave a space when permitted. It SHALL reuse the existing browser sign-in and authenticated request lifecycle. A denied operation SHALL NOT be presented as a successful join or as a reason to renew an otherwise valid session. On sign-out or a session change, displayed space data and pending invite input SHALL be cleared, and responses from the previous session SHALL NOT repopulate them.

#### Scenario: An invitation requires a deliberate action
- **WHEN** a signed-in user enters a share code
- **THEN** the app SHALL require confirmation before attempting to join and SHALL display the space only after the server confirms membership or the space list reflects it

#### Scenario: Session changes during a space request
- **WHEN** the user signs out or switches accounts while a request is in flight
- **THEN** its delayed result SHALL NOT expose the previous account's space data or invite codes

### Requirement: Android exposes the active space throughout the app

Android SHALL allow a signed-in user to select an active space from their current memberships and to switch to another. The selected space SHALL be shared across screens within the authenticated app session. New space-scoped actions SHALL use the selected space explicitly, without the selection itself granting access. Android SHALL support having no active selection, and SHALL clear the selection if the account leaves that space, a refreshed membership list no longer includes it, or the app session ends or changes. Persistence across process restarts is not required.

#### Scenario: Switching changes the space used in other screens
- **WHEN** a user switches from space A to space B and navigates to another part of the app that needs the space context
- **THEN** it SHALL see B as the active space, and a delayed response for A SHALL NOT be presented as B's data

#### Scenario: The active space is no longer available
- **WHEN** the user leaves the selected space, the app learns that membership has ended, or the user signs out or switches accounts
- **THEN** the previous space SHALL no longer be active anywhere in the app
