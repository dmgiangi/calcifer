# Spec Delta

## Purpose

Allow Hibi users to close their own Hibi account from Android or the public website while protecting remaining members' shared Shopping data and stating what happens after a backup restore.

## ADDED Requirements

### Requirement: A verified requester can delete only their own existing Hibi account

The backend SHALL expose one account deletion operation for both Android and the website. Android SHALL authorize it with a valid Hibi access credential. Web verification SHALL use Google OpenID Connect Authorization Code with PKCE S256 and require an existing bound Hibi account; it SHALL NOT depend on permission to register a new account. The backend SHALL require unexpired, single-use state bound to the initiating browser and validate the nonce and dedicated audience of the assertion returned by the code exchange. It SHALL issue only a short-lived, host-only Secure and HttpOnly cookie scoped to deletion of that same account, with no refresh credential or access to other Hibi resources. Browser deletion requests SHALL require the exact Hibi website origin. Neither flow SHALL accept a client-supplied target account, use email to identify an account, nor change the user's Google account. The operation SHALL require deliberate confirmation and SHALL NOT run on page load, sign-in or cancel.

#### Scenario: Google verification finds no Hibi account
- **WHEN** a visitor completes Google verification with an unbound identity, even if Hibi signup is open
- **THEN** the backend SHALL reject the web verification without admitting, binding or provisioning an account or issuing a deletion credential

#### Scenario: A credential is used outside its scope
- **WHEN** a caller presents an invalid, expired or replayed web proof, a Google token directly to the deletion endpoint, a web deletion credential to Shopping, or a valid session with another account as the target
- **THEN** the request SHALL NOT grant access, select that other account or change any data

### Requirement: Account deletion removes access and personal data together

A confirmed deletion SHALL remove all sign-in bindings and corresponding account admission data, invalidate all Hibi sessions and their refresh credentials, and remove account-specific preferences such as personal cart order. It SHALL end active space memberships, revoke pending invitations as defined by the shared spaces requirements, and apply the Shopping and archive retention rules. Any retained historical account reference SHALL be an internal identifier only, SHALL NOT resolve a sign-in or a profile, and SHALL NOT grant access. The live-data changes SHALL commit atomically. The backend SHALL prevent in-flight sign-in, renewals and account mutations from recreating access or personal data under the retired account. The clients SHALL show completion only after the backend confirms the operation, not on an ambiguous result. Concurrent or repeated confirmation SHALL NOT delete another account or repeat side effects.

#### Scenario: The account has sessions on multiple devices
- **WHEN** one authenticated device confirms account deletion and the backend confirms success
- **THEN** all access and refresh credentials for the deleted account SHALL fail, the Google binding and associated admission SHALL be gone, and personal cart order SHALL be removed
- **AND** other members' account access and shared Shopping data SHALL follow the shared-space and Shopping retention rules

#### Scenario: A deletion competes with renewal or a resource write
- **WHEN** deletion overlaps an access renewal, a sign-in, a membership write or a Shopping update
- **THEN** no credential for the retired account SHALL remain usable after deletion, and no later write under that account SHALL restore removed personal data or memberships

#### Scenario: A confirmed request does not receive a success response
- **WHEN** the server reports failure or the client cannot determine whether deletion completed
- **THEN** the client SHALL NOT claim deletion succeeded, SHALL explain how to retry safely or reach support, and SHALL NOT submit deletion automatically again

### Requirement: Journal-managed recovery does not restore deleted identities

In `required` mode, Hibi SHALL keep the minimum deletion records needed to reconcile retained backups separately from the database snapshots. A restore SHALL reconcile and verify the deletion records, including requests with a durable confirmed intent, before public service is reopened. Reconciliation SHALL remove obsolete bindings and credentials and reapply applicable data cleanup to the restored state without touching a later account for the same user. It SHALL also reapply deletion of spaces and all child data when the last active membership ended, including by voluntary leave, without touching a later space with the same name. If required records are missing, unreadable, or cannot be verified, the restored stack SHALL NOT serve public traffic. Backup copies and reconciliation records SHALL have documented retention windows and limited access.

#### Scenario: Recovery uses a snapshot from before a deletion
- **WHEN** an operator restores a snapshot containing the deleted account's identity, sessions and associated data
- **THEN** reconciliation SHALL remove or redact that data before public traffic can use the database
- **AND** the retired account's credentials SHALL fail and unrelated accounts and memberships SHALL remain usable

#### Scenario: Recovery uses a snapshot from before a space was deleted
- **WHEN** the restored snapshot contains a space that later lost its last active member and was deleted
- **THEN** reconciliation SHALL remove that space and all child records, even if the snapshot still shows memberships that ended later, and SHALL preserve newly created spaces with the same name

#### Scenario: Recovery cannot establish coverage
- **WHEN** the restoration cannot verify the required deletion records for the selected snapshot
- **THEN** Hibi SHALL keep the restored service closed to public traffic

### Requirement: Database-only deletion commits without an independent journal

An operator MAY explicitly set `HIBI_DELETION_JOURNAL_MODE=database-only` on an unenrolled Google backend. Android and the configured website SHALL use the same authenticated, atomic deletion operation; no independent intent or checkpoint SHALL be written. Last-member space purging SHALL remain active. Unmanaged mode SHALL still disable these operations. Neither mode SHALL bypass required recovery for a journal-enrolled installation. The public privacy notice SHALL state that a disaster restore can bring back accounts and related data deleted after the restored snapshot and that such deletions are not automatically reapplied.

#### Scenario: A deletion is confirmed without a journal
- **WHEN** a verified requester confirms deletion in `database-only` mode
- **THEN** the backend SHALL report success only after the active PostgreSQL transaction commits, with the same cleanup and revocation rules as journal-managed deletion

#### Scenario: Disaster recovery uses an older unenrolled snapshot
- **WHEN** a `database-only` installation recovers from a snapshot taken before deletion
- **THEN** data deleted after the snapshot MAY reappear without automatic reconciliation
- **AND** operators SHALL keep restoration isolated until restored sessions, deletion grants and pending authentication challenges have been invalidated and reopening is approved

### Requirement: Android confirms account deletion without leaving Hibi

The Account deletion action SHALL open a localized native confirmation directly, without a submenu, browser or website. It SHALL explain that deletion is permanent, affects the Hibi account rather than Google, and ends access to spaces and sessions. Cancel or Back before submission SHALL close confirmation without a request. During submission Android SHALL expose progress and prevent duplicate submissions. After a confirmed deletion, Android SHALL clear the Hibi credentials and account-scoped state on the current installation, prevent late responses from repopulating that state, show the result and return to sign-in. Unrelated installation preferences such as theme and language SHALL remain intact.

#### Scenario: The user cancels native confirmation
- **WHEN** the user taps **Elimina account** in the Account wheel and then cancels or presses Back
- **THEN** Hibi SHALL return to the signed-in section without deleting anything or opening the browser

#### Scenario: Native confirmation succeeds
- **WHEN** the user explicitly confirms and the backend confirms deletion
- **THEN** Hibi SHALL show the localized deletion result, clear account data and return to sign-in without restoring the prior session on restart

### Requirement: The Hibi web app offers one signed-in account action

The enabled home page SHALL offer **Accedi**, which starts Google sign-in directly. After successful sign-in, the user SHALL arrive at the web app's account view without an intermediate deletion landing page. The public `/delete-account` route SHALL also let a visitor verify the same Google identity used in Hibi without Android or a new registration. The signed-in account view SHALL present **Cancella account** as its only account action. Selecting it SHALL open a separate confirmation state with a way to cancel; it SHALL NOT immediately submit deletion. Confirmation SHALL explain the consequences and link to the public deletion and retention information. The site SHALL announce progress and success or actionable failure, and discard the web credential after success. The portal SHALL NOT receive Google assertions or expose the OAuth code or deletion credential to JavaScript, portal URLs, analytics or logs. The only browser storage for the Hibi deletion credential SHALL be the short-lived HttpOnly cookie.

#### Scenario: A visitor signs in from the home page
- **WHEN** the visitor selects **Accedi** on the enabled home page and Google verifies their existing Hibi identity
- **THEN** Hibi SHALL display **Cancella account** as the only account action and SHALL NOT send a deletion request

#### Scenario: A visitor has uninstalled Hibi
- **WHEN** the visitor opens the direct link, verifies their existing account with Google and explicitly confirms deletion
- **THEN** the website SHALL complete the flow and display the confirmed result without requiring installation of Android Hibi

#### Scenario: The visitor opens or cancels confirmation
- **WHEN** a verified visitor selects **Cancella account** and then cancels before submitting
- **THEN** the site SHALL send no delete request and return to the single-action account view
