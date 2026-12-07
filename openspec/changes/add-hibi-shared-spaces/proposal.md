# Proposal

## Why

Hibi users can sign in but cannot create a space to share with another user. Hibi needs durable account IDs and space memberships so shared permissions do not depend on a token, email address, or login method.

## What Changes

- Create Hibi accounts just in time after an eligible Calcifer login. Keep login identity bindings separate from Hibi accounts and preserve the existing issuer, Hibi admission rules, and Android sign-in and renewal flow.
- Let eligible Android users create and list spaces, select an active space shared across the app, share an invitation, and explicitly accept it. The creator and invited members receive the same role, with no creator-only privileges.
- Identify spaces by a stable ID, not by name. Names are not globally unique: creation is blocked only if the requesting account is already an active member of a space with that name. This check does not restrict accepting invitations.
- Let any member leave, including the last. Retain the space and every period of membership, including repeated joins and departures by the same account, with its account reference and join and leave timestamps. A space with no active members remains stored and is not accessible or recoverable in this version.
- Keep invitations separate from memberships. As the initial sharing model, use a short-lived, single-use share code for one already eligible Calcifer user, including someone who has never opened Hibi. The code is not tied to an email; someone who receives a forwarded code can redeem it if already eligible for Hibi.
- Persist accounts, login bindings, spaces, memberships, and invitations in PostgreSQL. Have the backend apply versioned schema migrations automatically before serving requests.
- Deliver the feature end to end: verify the production Auth Server contract for Hibi, deploy the PostgreSQL-backed Cloud API, and update the owner-authorized Android device with the signed APK. Complete production acceptance before closing the change.
- Do not add public registration, new authentication methods or issuers, email verification or linking, account reconciliation, or invitation-based admission to Hibi. Do not add member expulsion or space deletion in this version.

## Capabilities

### New Capabilities

- `hibi-account-identities`: Stable Hibi accounts, just-in-time Calcifer identity bindings, and durable, automatically migrated persistence.
- `hibi-shared-spaces`: Space creation, equal membership and membership history, single-use invitations, and an app-wide active space backed by server-side authorization.

### Modified Capabilities

None. Existing Hibi sign-in, refresh, widget, App Link, and protected time behavior remain unchanged.

## Impact

- `app/hibi-backend/`: Rust login identity interface, PostgreSQL access via SQLx, versioned migrations, and authenticated account and space APIs.
- `app/hibi-android/`: Screens for spaces and invitations, plus app-wide active-space state scoped to the existing authenticated session.
- Auth Server: Verify the deployed issuer and Hibi client contract, including App Link callback compatibility and refresh rotation. Release a new Auth Server revision only if a reviewed Hibi dependency requires it. Do not bundle unrelated changes, change account grants, or deploy Hibi resources to `calcifer-home`.
- `calcifer-cloud` Hibi overlay: Provision a dedicated PostgreSQL database and scoped role, set up off-node backups and verify restore, then activate database connectivity and the new API routes using the verified image digest.
- Android: Normally deliver the signed in-place update after verifying the production backend. The owner approved installing the APK first on the connected Samsung so it could be disconnected; production acceptance still waits for the backend. Provisioning and device operations use their approved targets and procedures.
