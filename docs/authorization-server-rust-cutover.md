# Authorization server: Java-to-Rust cutover runbook

This runbook is not approval. Do not publish, push to a Flux-watched branch,
change production Redis or SOPS inputs, or apply anything to either cluster
until the operator explicitly approves that action. Use GitOps for production
changes, not direct applies. Keep the canonical issuer `https://auth.calcifer.tech`,
DNS/TLS, signing material and `kid`, and client registrations unchanged.

The Java cutover and rollback procedure below is historical. Retiring the
legacy Redis principal and Secrets closed the Java rollback window; do not
revert the original cutover by itself. The published Java image and Git
history remain available for audit.

## 1. Offline render rehearsal for Rust releases

From `app/authorization-server/`, use the pinned Rust toolchain and `kubectl` with
Kustomize support. This test uses a synthetic digest by default:

`cargo test --locked --lib test_support::gitops::gitops_rehearsal -- --ignored --exact`

For a later approved candidate, set `AUTH_CANDIDATE_DIGEST` to the manifest digest
(`sha256:` plus 64 lowercase hex digits). The test uses it as text only; it
never pulls an image or proves its architecture or provenance. Never substitute
a Docker image ID for the registry manifest digest.
See [candidate verification](authorization-integration.md#rust-release-candidates-no-deployment)
for the artifact and `linux/amd64` checks.

The test copies an explicit allowlist of local base, overlay, and Cloud Redis
inputs to an automatically cleaned directory under `/tmp`, outside Flux. It
writes empty-value Secret stubs in place of the known SOPS filenames without
opening the originals. It renders the current Rust baseline, a hypothetical
next Rust release and rollback with `kubectl kustomize` only. It checks that both
candidate overlays change only the image digest, and that restoring both image
patches restores the full baseline render, including the existing Redis ACLs
and Secret references. The test doesn't perform a Git revert, prove ACL
enforcement, run an issuer, or validate Redis capacity or Flux convergence.
Never apply or commit any of its synthetic files.

## 2. Evidence and approval before production changes (OpenSpec 5.3)

The Java rollback uses an existing image, with no rebuild. Before cutover,
Cloud and Home used Java 0.2.5
(`sha256:f0724262e09837769d8ad3eb4dfea52a25695841ee6a744d9e55565dbbdc0cbc`),
which started in isolation but failed to save a Redis session at `/login/csrf`.
Published Java **0.2.4** at
`sha256:8047a5aa99c270097f4ff6b7bb5133e033fb92bef2d69cbaec5a8cfabda51c31`
passed the isolated image-only rehearsal. Keep the chosen rollback image,
`auth` and `redis-auth` through the rollback window. Its source is retained in
Git (`1925f7c` for 0.2.4); no Java source or build is needed for rollback.

To rehearse one-edge rollback on a local Linux Docker host, preload the pinned
Java and Redis images, set `AUTH_ROLLBACK_IMAGE` to the full Java digest
reference, and from `app/authorization-server/` run:

`cargo test --locked --lib test_support::redis_contract::mixed_edge_rollback -- --ignored --exact`

Set `REDIS_IMAGE` to the pinned Redis image if overriding the default. The test
uses loopback-only services and synthetic state without modifying GitOps or
live Redis. The passing rehearsal seeds and restores sessions with the same
Java version; it does not establish whether 0.2.4 reads sessions written by
0.2.5. Be prepared for reauthentication during the baseline switch.

- **Artifact:** Record the reviewed source commit, successful CI/smoke run,
  immutable `linux/amd64` manifest digest once available, and evidence that it
  points to the exact tested image. Record the pinned Java digest and baseline
  Git revision for both clusters; ensure the Java image remains pullable and
  its `redis-auth` Secret and `auth` namespace remain intact.
- **Isolated, two-edge rehearsal:** Use synthetic identities, keys, client
  registrations and disposable Redis; keep production DNS and traffic untouched.
  Test the canonical hostname through separate Cloud/public and Home/LAN paths
  using isolated DNS or test client overrides that preserve Host/SNI. Record
  discovery and JWKS, readiness and current mode at each edge, Grafana browser
  and machine/ForwardAuth access, Home Assistant and Homepage login, and
  connected session/flow continuity across roles and restart. Interrupt only
  the isolated Redis path: Cloud must fail closed for stateful requests, Home
  must support LAN password login after entering isolation, and reconnect must
  gate requests during recovery and return both to shared state. Verify an
  in-flight stateful flow must restart across the Java/Rust boundary in either
  direction, while otherwise valid unexpired JWTs still verify. Delay one edge
  in the isolated test and rehearse reverting both while only one serves Rust.
  Record pass/fail per edge; an offline render alone is not acceptance.
- **Written operator approval:** Record who can promote and who can call and
  execute rollback, the maintenance window (UTC and timezone), the maximum
  convergence time from when the cutover becomes Flux-visible, and the end of
  the rollback/retention window. Agree on per-edge acceptance checks and their
  deadline, the rollback verification deadline, and the escalation contact.
  Communicate the possible reauthentication and restarted OAuth flows during
  independent Flux reconciliation. Missing approval, missing evidence, or a
  failed gate means no-go.
- **Establish the rollback baseline before Rust.** With separate operator
  approval, pin 0.2.4 in both overlays in a Java-only GitOps commit. Change
  only the image references; keep `auth`, `redis-auth`, issuer, and signing
  material. Verify both clusters reach the baseline revision, remain connected,
  and accept a fresh canonical login. Stop if either edge fails. Record this
  revision as the baseline for the Rust promotion so reverting that promotion
  restores 0.2.4, not 0.2.5.

## 3. Stage Redis separately, only after approval

1. **Measure headroom before staging.** Use existing authorized Redis exporter
   and pod telemetry; don't broaden either app ACL to collect metrics. Record
   peak `redis_memory_used_bytes` and `redis_memory_max_bytes` for Cloud
   `authorization-state-redis` and the Redis container's peak working set/RSS
   and limit. The current manifest sets Redis `maxmemory 192mb`,
   `maxmemory-policy noeviction`, and a `256Mi` Redis container limit. Confirm
   the actual limits; account for AOF rewrite and other process overhead not
   covered by Redis's eviction accounting. From isolated representative load,
   estimate the incremental peak Rust footprint (including overlapping
   generations and traffic during rollback retention). Compare that estimate
   plus an operator-agreed reserve with **both** the Redis limit minus current
   usage and the container limit minus current usage. Check recent OOM/restarts,
   rejected writes and persistence health. Record numbers, time range, and
   approved margin; missing telemetry, unstable writes, or insufficient margin
   are no-go. Do not raise limits, change eviction policy, or flush keys as part
   of this cutover.
2. **Create a second principal and Secrets, not a rotation.** Using the approved
   SOPS workflow and secure tooling, create distinct Rust Redis credentials in
   `authorization/redis-auth-rust` under
   `clusters/calcifer-cloud/apps/authorization-state` and
   `clusters/apps/authorization-server/overlays/home`, respectively. On Cloud,
   the authorization overlay uses the Secret from the Redis app rather than
   declaring it again. The Secret keys are `AUTH_STATE_REDIS_USERNAME` and
   `AUTH_STATE_REDIS_PASSWORD`; both clusters use the same Rust principal on
   Cloud Redis. Reference the Cloud Secret from the Redis container when adding
   its second ACL line. Grant that principal only `~auth-rust:*` and
   `+auth +eval +get +set +exists +del`, with no broad categories, no access to
   `auth:*`, and no global `SCAN`. Cleanup is by per-key TTL, not a scan or
   deletion of the other implementation's records. Keep the original Java ACL
   and `redis-auth` refs (including existing Redis probes and exporter) intact.
   Commit only SOPS-encrypted Secret manifests. Keep plaintext credentials and
   generated ACL files out of Git, shell arguments, logs, and the release record.
3. **Reconcile and verify the staging change on its own.** Cloud Redis generates
   its ACL file at startup; treat the separately approved restart of this
   single replica as potentially disruptive and verify persistence and Java
   readiness, connected mode and login through both edges before proceeding.
   Confirm Flux can reconcile the encrypted Secrets and use the approved
   credential-handling path to check that the Rust principal can use only its
   keyspace and required commands. Verify cross-prefix access is denied in
   both directions (including script key access), and confirm headroom and
   stable Redis writes. Do not enumerate production keys or print record
   contents. Keep a separate staging revision so a cutover revert does not undo
   the Redis stage.

## 4. Promote and observe, or revert both

1. **Promote only within the approved window.** In one reversible GitOps commit,
   update both overlays to the same verified `linux/amd64` digest and set
   `AUTH_STATE_REDIS_NAMESPACE=auth-rust`. Change both Redis username/password
   `secretKeyRef` names to `redis-auth-rust` (same key names) and keep all other
   identity, routing, and health inputs unchanged. Record the cutover commit,
   operator, Flux-visible start time, and the resulting convergence deadline.
2. **Check both edges independently.** On `calcifer-cloud` and `calcifer-home`,
   record the Flux observed revision and Ready condition, Deployment rollout
   and running digest, status of `/actuator/health/liveness` and
   `/actuator/health/readiness`, and connected Redis mode from approved service
   telemetry. Test canonical login using public DNS from outside Home and using LAN
   DNS from Home; confirm the clients and JWTs against the acceptance criteria.
   Record timestamps and outcomes, not tokens, cookies or other credentials.
   One Ready cluster does not count as convergence. An unexpired JWT follows
   its normal validation rules; a session or pending code cannot cross the
   implementation boundary. Avoid extending the mixed-version window.
3. **Rollback on either missed deadline or any acceptance regression.** The
   designated operator reverts the cutover commit in Git and lets Flux
   reconcile **both** clusters, even if only one reached Rust. Do not revert
   the Redis staging commit as part of this response. Confirm both observed
   revisions and Ready conditions, the prior Java digest, namespace `auth` and
   refs to `redis-auth`, connected mode and canonical login at each edge. If
   either edge fails rollback verification by the agreed deadline, escalate
   and keep the incident open. Do not rebuild, copy or delete state, or rotate
   keys to roll back. Users may need to restart login or pending flows again.
4. **Retain rollback inputs.** Keep the Java image, ACL and references and both
   Redis namespaces through the agreed rollback window. Retiring wiring or
   deleting state or credentials is a separate operator-approved action; do
   not do it here. The legacy Redis principal also serves Redis probes and the
   exporter. Move those to dedicated credentials before revoking legacy access.
