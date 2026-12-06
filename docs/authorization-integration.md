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

## Operational rules

- Never trust a cluster name or an incoming identity header as authorization.
- Keep client secrets, signing material, and the password hash in SOPS.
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
this does not change the image currently pinned by Flux. The prior published
Java image remains the rollback target, with its original Redis settings.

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
(cd authorization-server && cargo build --locked --release --target x86_64-unknown-linux-gnu)
docker buildx build --load --platform linux/amd64 --provenance=false \
  -t calcifer-authorization-server-rust-candidate:0.2.0-rc.1 authorization-server
image_id=$(docker image inspect --format '{{.Id}}' calcifer-authorization-server-rust-candidate:0.2.0-rc.1)
(cd authorization-server && AUTH_RUNTIME_IMAGE="$image_id" cargo test --locked --lib \
  test_support::runtime_image::runtime_image -- --ignored --exact)
```

Run `cargo test --locked` from `authorization-server/` for the unit and HTTP
contract suites. The focused Redis contract needs a local Docker daemon and
uses the same pinned image as CI. Preload that image before running:

```sh
redis_image=redis:8.12.0-alpine@sha256:5af80107c1eeecb484a2269b80a26d12bfa6521787da4663bd9f19f60a163483
docker pull --platform linux/amd64 "$redis_image"
(cd authorization-server && REDIS_IMAGE="$redis_image" cargo test --locked --lib \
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
both overlays in one reversible commit. Retain the Java digest and its matching
Redis wiring for rollback. Flux reconciles the two clusters independently.
