# Tasks

## 1. Compatibility fixtures and Rust dependencies

- [x] 1.1 Capture language-independent HTTP fixtures from Java using synthetic users, keys, and client registrations. Verify discovery and JWKS, token and UserInfo claims, supported and denied flows, SSO/logout, the client catalog, and ForwardAuth outcomes without logging identity secrets or generated credentials.
- [x] 1.2 Evaluate maintained Rust issuer components and supporting crates against the fixture surface. Record required features, dependencies, and gaps; obtain dependency approval before adding crates, then verify a pinned, locked `linux/amd64` build.

## 2. Rust identity and client contracts

- [x] 2.1 Load and validate the existing catalog, environment, and mounted key contracts. Test startup rejection for missing or inconsistent inputs and verify diagnostics never contain supplied secrets or password hashes.
- [x] 2.2 Implement canonical discovery, public-only JWKS, JWT signing and verification, and client credentials. Verify prior-implementation JWT interoperability in both directions with a shared synthetic test key, including expected issuer, key ID, audiences, claims, and expiry.
- [x] 2.3 Implement local password login, Google OIDC login, central session and logout behavior, and existing login assets. Verify bcrypt and Argon2id compatibility, CSRF, verified-email allowlisting, and consistent identity across providers against stubbed upstream responses.
- [x] 2.4 Implement authorization-code OIDC, PKCE, UserInfo and interactive client policies. Verify invalid redirect URIs, invalid PKCE, unsupported grants/scopes, single-use codes, and policy changes after a session was issued, as well as successful flows for configured clients.
- [x] 2.5 Implement Grafana ForwardAuth under the current ingress trust boundary. Verify browser handoff, valid machine-token headers, and rejection of invalid tokens, audiences, subjects, or scopes against the Java fixtures.

## 3. Redis and availability

- [x] 3.1 Implement versioned Redis sessions and authorizations under the Rust namespace and one-time code consumption. Preserve the current client behavior (no consent records are produced). With real Redis, verify restart and cross-role continuity, concurrent redemption, expiry, and rejection of foreign state with no reads or writes in the Java namespace.
- [x] 3.2 Bind each stateful request to one route. Verify Cloud fails closed, Home switches only after the failure threshold to a fresh local epoch, and ambiguous writes are not retried locally; use a controllable clock and injected failures.
- [x] 3.3 Implement gated Home recovery and obsolete-generation cleanup through per-record Redis TTLs. Verify draining, lease and gate expiry, a single generation advance after a lost response, and rejection of old session and code identifiers; ensure cleanup cannot touch Java keys.
- [x] 3.4 Match the Kubernetes health and readiness contracts and the Prometheus and logging integrations. Verify readiness and liveness through connected, isolated, and gated modes, resource requests/limits in both overlays, and the absence of sensitive values in diagnostics.

## 4. CI and candidate release

- [x] 4.1 Set up fast Rust PR checks and focused release integration tests with real Redis and both service roles. Verify a failing behavior test blocks promotion and that the normal release workflow shows test and image build durations in separate steps; remove GraalVM-specific checks without dropping required runtime coverage.
- [x] 4.2 Package and smoke-test the exact non-root, read-only `linux/amd64` release image. Verify startup, probes, discovery and JWKS, and check that the tested artifact is the one published and digest-pinned in both overlays; validate version checks and render both overlays without affecting production.
  GitHub Actions built and tested the candidate in run `47711521604` and published the verified artifact without rebuilding in run `47713871358`. Both overlays pin its registry manifest digest.

## 5. Rehearsal and controlled cutover

- [x] 5.1 Prepare narrow SOPS-managed Redis access for Rust and compatible digest/config patches for both overlays, retaining Java access and checking Redis capacity. In isolation, verify namespace separation and that reverting the cutover commit restores the old digest and credentials reference in both rendered overlays.
  Commit `f6c104e` staged Redis access separately. Both principals and namespace restrictions were verified; the reverse cutover patch restores the Java baseline without undoing staging.
- [x] 5.2 Rehearse with isolated Cloud/Home paths, Grafana browser and machine access, Home Assistant, and Homepage. Record restart persistence, Home LAN password login offline, Cloud fail-closed behavior, automatic recovery, cross-version reauthentication, and rollback while only one cluster has switched.
- [x] 5.3 Document and obtain explicit operator approval for the production window, convergence deadline, and rollback window. After approval only, establish and verify the Java rollback baseline (0.2.4) on both clusters, stage Redis access, promote the verified Rust digest and matching configuration together, and record readiness, mode, and canonical login on both clusters; if convergence or acceptance fails, revert the cutover and confirm both clusters return to the verified Java baseline.
  Operator-approved rollout: Java baseline `4a21823`, Redis staging `f6c104e`, Rust promotion `08bdbe4`. Rust converged on both clusters before the deadline; the operator verified public and LAN login. See [production verification](rust-validation.md#production-publication-and-cutover) for timing and rollback retention.
- [x] 5.4 Remove the Java source and GraalVM build/release workflow ahead of cutover, keeping the source in Git history and leaving the published Java image and matching Redis settings intact.
  Commit `414fcf5` removed the Java sources, Maven build and legacy release workflow. Verified that none remains in the current source tree or CI. This does not establish live cutover or authorize removing the retained rollback wiring.
- [x] 5.5 Verify functional rollback in isolation using a published Java image and the matching Redis settings, without rebuilding during rollback. Java 0.2.4 passed the mixed-edge rehearsal; verify the baseline on both live paths as part of 5.3 before Rust promotion.
- [x] 5.6 After the agreed rollback window, review superseded Java runtime wiring. Keep the published image and audit references; treat removal of retained Redis access or data as a separate operator-approved action.
  The operator approved ending the rollback window early and restarting Redis. Commit `d1d2e17` moved probes and exporter to distinct scoped credentials, revoked the Java Redis principal, and removed both legacy Secret resources. Flux, Redis persistence and metrics, and connected Rust readiness passed on both clusters. No published image or Redis data was deleted.
