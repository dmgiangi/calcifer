# Proposal

## Why

The Rust Authorization Server already declares users, groups, and memberships in a catalog, but its password fallback is limited to one configured account. Per-user local credentials make password login available to more than one authorized user and let development and test instances authenticate without Google accounts or production identities.

## What Changes

- Keep one authoritative configuration catalog for users, declared groups, and each user's group memberships. Support Google-only, password-only, and dual-method accounts, each with a stable canonical subject.
- Allow multiple accounts to opt into local password login with distinct usernames and individually resolved password hashes. A password-only account can have no Google identity or email. A password login does not verify an email address.
- Keep the existing administrator login, identity claims, and client authorization policies compatible during transition. Protect credential material with the existing SOPS Secret workflow on both clusters; keep password values and hashes out of plaintext Git and logs.
- Add independent, disposable local-account fixtures and runbook instructions for provisioning, rotating, disabling, and testing local access without personal credentials.
- Keep this change separate from the Rust cutover and from Hibi. No Hibi client, application groups, Android changes, new OAuth grants, account self-registration, or password reset service.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `authorization-user-groups`: Extend the declarative identity catalog to support password-only accounts and correct email claims while retaining configured memberships and stable canonical subjects.
- `cluster-identity-bridge`: Extend the browser password fallback to multiple explicitly configured accounts, preserving equivalent Cloud and Home behavior and the existing administrator path.

## Impact

`authorization-server/` configuration, browser login, OAuth claims and UserInfo, and isolated test fixtures; authorization-server operations documentation and eventual paired Cloud/Home Secret and configuration rollout. No deployment or real credential provisioning is assumed by the proposal.
