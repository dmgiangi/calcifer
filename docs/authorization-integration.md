# Application identity integration

Applications in both clusters validate the same OIDC issuer:

```text
https://auth.calcifer.tech
```

They must not configure separate Cloud/Home issuers and must not infer
authorization from the cluster where a token was issued. `iss` is always
`https://auth.calcifer.tech`.

## Interactive applications

Register one confidential OIDC client per application. Use authorization code
with PKCE and the redirect URI registered for that application.

Connected authorization codes, consents, and browser sessions are stored in the
dedicated Cloud Redis service. The only supported stateful OAuth hostname is the
canonical hostname, which public DNS resolves to Cloud and the Home LAN DNS
override resolves to Home:

| Application location | Authorization, token, and user-info endpoint base | DNS behavior |
| --- | --- | --- |
| Cloud | `https://auth.calcifer.tech` | public Cloud edge |
| Home | `https://auth.calcifer.tech` | Home LAN split-horizon edge |

Keep `https://auth.calcifer.tech` as both the issuer/JWKS validation value and
the stateful endpoint base. The only registered Google callback is
`https://auth.calcifer.tech/login/oauth2/code/google`. The former
`auth-cloud.calcifer.tech` and `auth-home.calcifer.tech` endpoint profiles are
retired and must not be configured in clients or application discovery
overrides.

The initial administrator has the same canonical subject after either Google
or password login:

```text
sub:   user:admin
roles: [admin]
```

Applications map `admin` to their local administrator role. Email is a login
attribute, not the stable authorization identity.

When an application already has accounts keyed by a provider-specific subject,
it must perform a controlled one-time migration to the canonical subject. For
the single-tenant Grafana instance, email lookup is enabled only for this
adoption; new applications should key accounts directly by `sub`.

## Machine clients

Use a separate private client per workload and `client_credentials`. Request
only the scope required by the target API and validate issuer, audience,
signature, expiry, and scope. Do not use a browser client secret for API calls.

## Network locality

Cloud and Home applications use the same canonical endpoint. Redis is
authoritative while connected, so a restart does not discard unexpired state.
If Home loses Redis reachability, it enters isolation only between requests and
uses a fresh process-local epoch; isolated state is never copied to Redis.
Google login is unavailable without Internet access, while the local password
path remains available on Home. Recovery gates stateful requests, advances the
Redis generation once, discards Home-local state, and requires affected users
to authenticate again.

## Local password accounts

Declare users, groups and memberships once in `clusters/apps/authorization-server/base/clients.yaml`.
Application `allowed-groups` and `required-authentication-method` still apply after successful
password authentication. Keep `canonical-subject` stable: changing a login name or password does
not change the identity that applications receive.

Example catalog fragment (placeholders only; merge into the existing catalog and preserve its
other client and administrator settings):

```yaml
identity:
  groups: [admin, example-group]
  users:
    administrator:
      email: ADMIN_EMAIL@example.invalid
      canonical-subject: user:admin
      authentication-methods: [google, password]
      groups: [admin]
      local-username: ADMIN_USERNAME
      password-hash-env: AUTH_PASSWORD_HASH_ADMIN
    example-user:
      canonical-subject: user:EXAMPLE_SUBJECT
      authentication-methods: [password]
      groups: [example-group]
      local-username: EXAMPLE_USERNAME
      password-hash-env: AUTH_PASSWORD_HASH_EXAMPLE
```

- Usernames are nonempty printable ASCII with no spaces. Matching ignores ASCII case and does
  not trim. Each password user needs a distinct username, environment key and independently
  salted hash. Google-only users use `[google]`, require an email, and have no local fields.
  Password-only users can omit email. Without one, the issuer omits both email claims; a
  local-only email, if set, is unverified. An existing Google-bound email retains its trusted
  claim after password login, but that password session cannot satisfy a Google-required client.
- Each cluster's SOPS-managed `authorization/authorization-server-secrets` Secret must supply a
  key with the exact name from `password-hash-env`, for example `AUTH_PASSWORD_HASH_EXAMPLE`.
  The Deployment imports it as an environment variable. Do not put real hashes in the catalog,
  a ConfigMap, shell arguments, terminal output or plaintext Git. Use an approved hashing tool
  with private input and the secure SOPS editing workflow for each overlay. Prefer Argon2id v19
  (for example 19 MiB, two passes, one lane); the server caps it at 64 MiB, four passes and four
  lanes. Legacy bcrypt (`2a`, `2b`, `2y`, costs 4–14) is accepted; passwords of 72 bytes or more
  do not work with bcrypt. Sanity-check the selected hash parameters before a rollout.
- `AUTH_LOCAL_LOGIN_ENABLED` still controls password login. In per-user mode, **unset** both
  `AUTH_LOCAL_LOGIN_USERNAME` and `AUTH_LOCAL_LOGIN_PASSWORD_HASH` (do not set them to empty).
  Every declared password binding is validated even when local login is globally disabled.
  Legacy mode works with the existing single selected administrator and no per-user fields.
- Rotate by securely generating a new salt and hash for the new password, updating the SOPS
  entry in both overlays, and bumping the Deployment's `calcifer.tech/authorization-secrets-revision`
  pod-template annotation to reload both processes.
  The old password must then fail on both edges. Rotation does not end existing sessions. To
  disable one dual-method account's password access, remove `password` and both local fields
  before removing its Secret key; for a local-only account, remove the user and any client
  subject references. Disable all local login with the global switch. After convergence,
  removed/disabled password access cannot start a new session or use a restored password session
  to authorize, redeem a pending code, or call UserInfo. It does **not** revoke a signed JWT
  that a downstream service validates offline; it can remain usable until expiry.

### Isolated verification and paired rollout rehearsal

From `app/authorization-server/`, use the offline Rust suite; the browser contract generates
passwords and salts in memory, uses a loopback Google fixture (including unavailable mode), and
exercises code, PKCE, token and UserInfo requests. In a Linux user/network namespace with
`unshare` and `ip`, run `unshare --user --map-root-user --net sh -ec 'ip link set lo up; cargo test --locked --offline'`
for a loopback-only check. The Redis contract uses a separate disposable Docker Redis instance;
only run it with an already cached `linux/amd64` digest in `REDIS_IMAGE`, with no image pull:

```sh
cargo test --locked --offline --lib test_support::redis_contract::redis_contract -- --ignored --exact
cargo test --locked --offline --lib test_support::gitops::gitops_rehearsal -- --ignored --exact
```

The second command renders scratch Cloud and Home overlays with synthetic Secret inputs,
not the checked-out SOPS files. It checks the legacy pair, the candidate with the legacy catalog,
the per-user pair (same administrator credential and identity), and exact restoration of the
legacy render. To validate the rollback image as well as the render, set `AUTH_LOCAL_ROLLBACK_IMAGE`
to the exact image reference pinned in both overlays and preload its `linux/amd64` image. The
rehearsal rejects a different digest and runs `--check-config` without network access: the pinned
image must reject the per-user catalog and accept both restored legacy profiles. Without this
setting, the rehearsal tests the renders and the working build, not the rollback image.

**Live rollout requires separate operator approval after the completed Rust cutover.** First
promote the reviewed compatible Rust image to both edges with the unchanged legacy inputs and
verify the administrator. Then switch both profiles: preserve administrator username, hash,
subject, group and Google binding; rename the hash Secret key without changing the value;
remove the legacy environment inputs; and bump the Secret revision. Keep the feature image
with legacy inputs as a recovery option. If rolling back the image, restore its matching
legacy catalog, ConfigMap and Secret keys as a pair; do not put the per-user catalog on the
old image. Reverify both edges before relying on new accounts. This rollout does not reopen
Java rollback, change Redis configuration, or authorize live user provisioning.

## Operational rules

- Never trust a cluster name or an incoming identity header as authorization.
- Keep client secrets, signing material, and password hashes in SOPS.
- Keep Redis ACL credentials in the dedicated `authorization/redis-auth` Secret;
  provision that Secret out of band or through the repository's approved SOPS
  workflow before enabling the stateful release. No credential belongs in Git
  plaintext.
- Rotate the common signing material and equivalent client configuration in
  both clusters together.
- Do not log tokens, authorization codes, passwords, hashes, or email labels.
- Access tokens remain short-lived at five minutes; refresh tokens remain
  disabled. Generation recovery invalidates stored grants and sessions but does
  not revoke an already issued unexpired JWT.
- Follow `docs/homepage-operations.md` when adding a declarative client. Client
  metadata belongs in `clients.yaml`, secrets remain SOPS-encrypted, and Secret
  changes require an explicit Deployment revision bump.

## Rust release candidates (no deployment)

The **Stage Rust authorization server candidate** workflow is manual. Select a
reviewed commit and an unused SemVer version (for example `0.2.0-rc.1`; no
`+build` metadata). The workflow runs Rust tests and the browser and Cloud/Home
Redis contracts, renders both overlays without applying them, then builds and
smokes one `linux/amd64` image. It never publishes to GHCR or writes a GitOps
commit. The Java source and native build/release workflow have been retired;
this does not change the image currently pinned by Flux. The Java rollback
window is closed; use a compatible Rust image and its matching settings.

CI caches Cargo downloads separately from compiled dependencies. The pull
request and candidate checks use the same debug cache key; the optimized
`linux/amd64` build has its own release cache. Both compiled-cache keys include
the Rust toolchain, Cargo manifest, and lockfile. The application itself is
built and tested in each run, and the candidate workflow archives its image
before removing application outputs from the cache paths.

To build and smoke the candidate locally, run these commands from the repository
root on an x86-64 Linux host with the pinned Rust toolchain, Docker Buildx,
and OpenSSL. Ubuntu 24.04 matches CI's build host. The binary
links against the build host's glibc, so use a host with glibc no newer than
Debian 13's. The smoke test runs the production `--serve` entrypoint with
synthetic configuration and no Redis; the separate Redis contract exercises
both roles with a disposable Redis container.

```sh
(cd app/authorization-server && cargo build --locked --release --target x86_64-unknown-linux-gnu)
docker buildx build --load --platform linux/amd64 --provenance=false \
  -t calcifer-authorization-server-rust-candidate:0.2.0-rc.1 app/authorization-server
image_id=$(docker image inspect --format '{{.Id}}' calcifer-authorization-server-rust-candidate:0.2.0-rc.1)
(cd app/authorization-server && AUTH_RUNTIME_IMAGE="$image_id" cargo test --locked --lib \
  test_support::runtime_image::runtime_image -- --ignored --exact)
```

Run `cargo test --locked` from `app/authorization-server/` for the unit and HTTP
contract suites. The focused Redis contract needs a local Docker daemon and
uses the same pinned image as CI. Preload that image before running:

```sh
redis_image=redis:8.12.0-alpine@sha256:5af80107c1eeecb484a2269b80a26d12bfa6521787da4663bd9f19f60a163483
docker pull --platform linux/amd64 "$redis_image"
(cd app/authorization-server && REDIS_IMAGE="$redis_image" cargo test --locked --lib \
  test_support::redis_contract::redis_contract -- --ignored --exact)
```

For separately approved publication, dispatch **Publish Rust authorization
server candidate** from `master` with the successful `candidate_run_id` and
its `version`. The workflow verifies the candidate's source revision, archive
checksums, and image config, then pushes the exact tested `linux/amd64` image
using the repository's `GITHUB_TOKEN` with package write access. It does not
rebuild. An existing tag is accepted only if it already points to that image;
it is never overwritten. Use the verified registry manifest digest in the
workflow summary for GitOps, not the candidate's local Docker image ID or
config digest. If GHCR rejects the workflow token, check that the GHCR package
grants this repository write access.

Publication alone does not authorize cutover. With explicit operator approval,
pin the same verified manifest digest and matching Rust state configuration in
both overlays in one reversible commit. Retain the prior Rust digest and its
matching configuration for rollback. Flux reconciles the two clusters independently.
