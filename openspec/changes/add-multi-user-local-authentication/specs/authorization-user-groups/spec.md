# Spec Delta

## MODIFIED Requirements

### Requirement: Human users are declared with stable identity, groups, and login methods
The Authorization Server SHALL maintain a configuration-driven catalog of human users and declared groups. Each human user SHALL have a unique stable canonical subject, one or more declared group memberships, and the interactive authentication methods permitted for that user. Users configured for Google SHALL have a unique configured Google email and SHALL match only a verified Google identity. Users configured for local password login SHALL have a unique local login identifier and an individual credential binding. A password-only account SHALL NOT require a Google identity or email. Unknown groups or methods, duplicate subjects, duplicate login identifiers within an authentication method, and invalid or ambiguous entries SHALL fail closed. Login SHALL NOT create or enroll users automatically.

#### Scenario: Configured Google user is mapped to the declared identity
- **WHEN** Google returns a verified email present in the catalog for a Google-enabled user
- **THEN** the Authorization Server SHALL resolve the configured canonical subject and groups for that user

#### Scenario: Unknown Google identity attempts sign-in
- **WHEN** Google returns a verified email that is not bound to a Google-enabled account in the catalog
- **THEN** the Authorization Server SHALL deny sign-in without creating an account or issuing an authorization

#### Scenario: Password-only user is declared without email
- **WHEN** the catalog defines a user with a local login identifier, a credential binding, a stable subject, and memberships of declared groups, without a Google identity or email
- **THEN** configuration validation SHALL accept the entry and local login SHALL resolve it to that subject and those groups

#### Scenario: Invalid user catalog is loaded
- **WHEN** the catalog contains a duplicate subject, ambiguous login identifier, unknown group, or unsupported authentication method
- **THEN** configuration validation SHALL fail rather than start with partial or ambiguous user permissions

## ADDED Requirements

### Requirement: Email claims reflect trusted identity data
The Authorization Server SHALL omit `email` and `email_verified` from issued tokens and UserInfo for users without an email. A successful local password login SHALL NOT itself establish verified email status. Existing verified Google identity bindings and the established email claim contract for existing clients SHALL remain compatible.

#### Scenario: Password-only user completes an OAuth flow with email scope
- **WHEN** an authorized local user without an email completes the browser flow and a registered client has requested the `email` scope
- **THEN** the issued tokens and UserInfo SHALL omit `email` and `email_verified` while returning the configured identity and authorization claims as applicable

#### Scenario: Existing administrator uses the local fallback
- **WHEN** the existing administrator with a trusted verified Google email binding completes an authorization with a local password
- **THEN** the established canonical subject, groups, and verified email claims expected by existing clients SHALL remain compatible
