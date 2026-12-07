# Authorization server operations

The Cloud and Home overlays each include a SOPS-encrypted Secret named
`authorization-server-secrets`. The encrypted copies use the same identity
material so either instance can validate tokens from the other. The Secret
contains these keys:

- `GOOGLE_CLIENT_ID` and `GOOGLE_CLIENT_SECRET`, to be supplied from a Google
  OAuth client whose authorized redirect URIs include:
  - `https://auth.calcifer.tech/login/oauth2/code/google` (the only supported callback)
- `GRAFANA_OIDC_CLIENT_SECRET` and `GRAFANA_API_CLIENT_SECRET`, generated as
  distinct random values.
- `AUTH_LOCAL_LOGIN_PASSWORD_HASH`, an Argon2id or bcrypt hash of the
  operator-chosen fallback password.
- `jwt-private-key.pem`, a PKCS#8 RSA private key generated locally.

Never place any plaintext value in Git or paste it into a terminal transcript.
Generate and edit the Secret in an editor running SOPS. Cloud and Home use the
same issuer, canonical user ID, client IDs, signing key, and password hash;
keep the encrypted copies synchronized when rotating them. Do not introduce a
cluster name into an application claim.

Until both cluster Secrets contain the password hash, keep
`AUTH_LOCAL_LOGIN_ENABLED=false` in the active overlay. Enabling the flag
without the hash intentionally fails startup rather than silently exposing an
unconfigured login path. Both repository overlays currently set the flag to
`true` because both encrypted Secrets contain the hash. To generate a hash
without putting the password in shell history, use an interactive
bcrypt-capable tool such as:

```sh
htpasswd -nB dem.gianluigi
```

Copy only the resulting hash into the SOPS-encrypted Secret. Never commit the
command output or the plaintext password.

Alternatively, update both existing encrypted Secrets with the repository
helper. It reads one password line from stdin, or hides the password when stdin
is a terminal:

```sh
python3 scripts/set-authorization-server-password.py
```

The helper requires `sops`, `htpasswd`, and access to the configured age key. It
verifies that both input files are encrypted, stages both updates, and prints
only a success message. It does not enable the login feature; after reviewing
the changes, set `AUTH_LOCAL_LOGIN_ENABLED=true` in both overlays.

`auth.calcifer.tech` remains the canonical issuer and compatibility path:
public DNS sends it to Cloud and Home LAN DNS sends it to Home. Stateful
browser flows use this same canonical hostname. Redis in Cloud is authoritative
while connected; Home uses a fresh process-local epoch during a private-transit
outage and never merges isolated state back into Redis. The retired
`auth-cloud.calcifer.tech` and `auth-home.calcifer.tech` names are not supported
OAuth endpoints.

Visiting `https://auth.calcifer.tech/` anonymously redirects to `/login`.
After a direct password or Google login, the canonical root leads to an
authenticated session page with logout. This is central SSO: an application
still owns its own cookie, but its later `/oauth2/authorize` request reuses the
valid authorization-server session and receives a fresh authorization code
without another credential prompt. Isolation epochs and Redis-generation
recovery deliberately invalidate that session and require a fresh login.

Client registrations can set `scope-descriptions` in `base/clients.yaml` to
explain permissions on the offline consent page. Each key must be listed in
that client's `scopes`; descriptions are plain text and don't grant access.
The page only displays requested permissions, including `offline_access`.
Missing descriptions fall back to the scope name with a note that no description
was provided. Deploy an issuer that supports `scope-descriptions` to both
clusters before applying a catalog with this field. Remove the field before
rolling back to an older issuer that rejects it.

Both overlays enable resilient state with the same `auth-rust` Redis namespace and
five-minute access-token lifetime. Cloud fails closed when Redis is unavailable;
Home keeps local password login available after the configured failure threshold
and recovers automatically when connectivity stabilizes. Both use the SOPS-managed
`authorization/redis-auth-rust` Secret. Cloud owns that Secret in the Redis app;
Home owns its matching copy in the authorization overlay. Redis probes and the
exporter use separate Cloud-only credentials from `redis-operations-auth`; neither
can access application keys.

The manual **Stage Rust authorization server candidate** workflow builds and
smoke-tests a `linux/amd64` image and saves it as an artifact. Publishing that
artifact to GHCR and promoting its digest to both overlays are separate steps.
See the [cutover runbook](../../../docs/authorization-server-rust-cutover.md).

Java no longer builds or runs from this checkout. Its published image and
historical Git revisions are retained, but the Java Redis access has been
retired. Do not revert the original cutover in isolation. For a future Rust
release, revert its digest promotion in both overlays. Do not use a mutable image
tag.

Safe operational checks and recovery:

- Render both overlays with `kubectl kustomize` and inspect only non-secret
  configuration. Use `sops filestatus` to confirm that both identity Secrets
  remain encrypted; never decrypt them into a terminal or CI log.
- Check `Certificate` readiness and expiry in each cluster. Home renewal needs
  its configured Azure DNS access while connectivity is available; an already
  issued certificate continues serving during a temporary Internet outage.
- Rotate the common signing key and client credentials by editing both Secrets
  with SOPS, releasing both overlays together, and validating both JWKS paths
  before retiring old material. Treat a suspected key compromise as an
  immediate coordinated rotation.
- Recover the password fallback with `htpasswd -nB dem.gianluigi` in an
  interactive terminal, copy only the resulting hash into both SOPS Secrets,
  then set `AUTH_LOCAL_LOGIN_ENABLED=true` in both overlays and verify the LAN
  outage path before enabling the public path.
- Roll back a bad image or configuration with a Git revert, then reconcile both
  Flux Kustomizations. Keep the two overlays on the same release digest.
