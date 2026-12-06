# Spec Delta

## MODIFIED Requirements

### Requirement: Google authentication is optional to local availability
Both instances SHALL accept only explicitly configured, verified Google identities when Google authentication is used, mapping each identity to its configured canonical subject and group membership. Both instances SHALL support independently configured local passwords, including the existing administrator fallback, backed by a distinct per-user Argon2id or bcrypt hash supplied through SOPS-managed Secrets so a Google outage does not prevent authentication where password login is enabled. Local password authentication SHALL be accepted only for users whose configured authentication methods explicitly include `password` and whose own credential verifies. A Google-only user SHALL NOT be authenticated by password, even when local password login is enabled for another user. Cloud and Home SHALL apply equivalent user and authentication-method configuration. A local login SHALL retain the normal browser OAuth/OIDC flow and client authorization policy, including a client's required authentication method. Missing, unsupported, or conflicting configured password bindings SHALL fail configuration validation. Invalid local credentials SHALL fail without disclosing whether the username is configured or eligible for password login.

#### Scenario: Home authenticates over LAN without Internet
- **WHEN** Home cannot reach Google and the configured administrator, whose authentication methods include `password`, submits the correct local password over the LAN path
- **THEN** the server SHALL complete the requested OAuth/OIDC authorization with the administrator's canonical subject and existing `admin` role

#### Scenario: Cloud authenticates while Home is unavailable
- **WHEN** the Home cluster or Home Internet path is unavailable and the administrator reaches a Cloud application
- **THEN** the Cloud instance SHALL independently complete an allowed Google or password authentication and issue a valid token with the same canonical identity and groups as Home

#### Scenario: Unconfigured Google identity attempts login
- **WHEN** Google returns a verified identity absent from the configured user catalog
- **THEN** authorization SHALL be denied without issuing a code or token

#### Scenario: Google returns an unverified email
- **WHEN** Google returns an allowed email without affirmative verified-email evidence
- **THEN** authorization SHALL be denied without issuing a code or token

#### Scenario: Google-only user attempts password login
- **WHEN** a user's configured methods include `google` but not `password`, and local password login is enabled for another user
- **THEN** the server SHALL reject that user's password authentication and SHALL NOT treat password login as a fallback for the Google-only account

#### Scenario: Google-only user signs in through Google
- **WHEN** a configured Google-only user authenticates with a verified Google identity
- **THEN** the server SHALL authorize the user with the configured canonical subject and groups without requiring or creating a local password

#### Scenario: Multiple password-only users sign in without Google
- **WHEN** two local-only users with different groups use their respective correct credentials with Google unreachable and the selected client permits their groups and authentication method
- **THEN** each SHALL be able to complete authorization and receive only their own canonical subject and configured group claims

#### Scenario: An invalid password attempt does not reveal account status
- **WHEN** a user attempts local login with an unknown username, a username not eligible for local login, or a password that does not match the named user, including another user's correct password
- **THEN** authorization SHALL fail without issuing a code or token or disclosing whether a local credential exists for that username

#### Scenario: Dual-method user signs in through either method
- **WHEN** a configured user successfully authenticates through Google and then through their own local password for a client that accepts both methods
- **THEN** both authorizations SHALL have the same canonical subject and groups

#### Scenario: Client requires Google authentication
- **WHEN** a user completes local password authentication but requests authorization for a client that requires Google authentication
- **THEN** the password session SHALL NOT satisfy that client's requirement or produce its authorization code

#### Scenario: Configured local password binding is invalid
- **WHEN** configuration references a missing or unsupported hash, or enables conflicting legacy and per-user password configuration
- **THEN** configuration validation SHALL reject the instance rather than silently enable a partial set of credentials

#### Scenario: Legacy administrator configuration continues to work
- **WHEN** an instance is upgraded with the existing valid single-account password configuration and no per-user password configuration
- **THEN** the same administrator credentials SHALL continue to work without changing the username, canonical subject, or groups
