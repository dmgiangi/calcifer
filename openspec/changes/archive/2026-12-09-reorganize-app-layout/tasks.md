# Tasks

## 1. Prepare and relocate

- [x] 1.1 Inspect staged, unstaged, untracked, and ignored entries for the five source trees by path only. Confirm destinations are free of conflicts and agree on a clean baseline if Hibi work is still in progress; verify that no unrelated work needs to be overwritten, moved, or staged.
- [x] 1.2 Move the five project roots to the destinations in `proposal.md`. Verify the Cargo manifests, Gradle wrapper/settings, Python project manifest, and firmware project files exist in the expected new roots and no old project roots remain.

## 2. Update path consumers

- [x] 2.1 Update authorization-server and Hibi backend GitHub Actions source paths, including any path filters, working directories, caches, Docker inputs, and artifact paths. Review each path against the relocated file or directory and validate the workflow definitions locally without dispatching publication or promotion.
- [x] 2.2 Update Hibi's Gradle integration paths and review checkout-root discovery in the relocated projects, including authorization-server GitOps/runtime-image checks, `therment` OTA tooling, and `update` inventory and tests. Verify each lookup targets the intended project or the unchanged `clusters/` tree rather than relying on the previous directory depth.
- [x] 2.3 Update path-sensitive ignore rules and review applicable SOPS rules. Use `git check-ignore` on representative generated and local-only paths and verify tracked encrypted files are unchanged apart from relocation, without decrypting or displaying their contents.
- [x] 2.4 Update current runnable commands and source links in developer and operator docs, including actionable references in active OpenSpec changes if present. Search for stale source paths in current consumers; leave historical references and unrelated cluster paths intact.

## 3. Verify the migrated checkout

- [x] 3.1 Run focused Cargo checks for authorization-server and Hibi backend, the `update` test suite including inventory path coverage, and `therment` local OTA tooling tests and available offline firmware build checks from their new locations. Record results and any missing prerequisites; do not flash devices or contact deployed services.
- [x] 3.2 Verify the documented Gradle build entry points from `app/hibi/android`. Run the real-service integration with the documented disposable emulators when available to confirm it builds and starts both relocated Rust services; report emulator coverage separately from build-only checks.
- [x] 3.3 Review the final diff for the expected moves and path updates only, check that `clusters/` and runtime identifiers are unchanged, and confirm no ignored outputs or credentials were added. Record the checks that passed, failed, or could not run.

### Verification results

- Authorization server: 33 Rust tests and the offline GitOps rehearsal passed. The separate Docker-dependent checks were not run.
- Hibi backend: 7 default Rust tests passed; the 7 PostgreSQL-dependent Rust tests remained ignored. The Gradle integration used its own disposable PostgreSQL and Redis instances.
- Update: all 133 tests passed offline, including checkout inventory and nested project path coverage. An initial `uv run` cache miss was resolved by using a fresh temporary environment and cached packages.
- Therment: 8 Python OTA tests and 43 Rust host tests passed. The separate Hawkbit backup test was not run because its helper was already missing at baseline.
- ESP32: the default Cargo check and an OTA-feature build passed with cached tools, synthetic configuration, and a fixture-only SOPS substitute in a network-isolated copy of the new layout. This does not verify release credentials, the production artifact, or any hardware.
- Android build: the integration APKs, design instrumentation APK, and host build-logic checks passed. The signed release task passed a dry run only; no owner signing material was accessed.
- Android integration: Gradle built and started both relocated Rust services. API 37 passed all scenarios. API 36 passed five of six on retry; shared spaces timed out in Chrome before showing offline approval. No login behavior was changed to make the relocation pass.
- Final review: all 220 moved files accounted for (200 byte-identical and 20 with the expected path edits). Workflow changes are path-only; `clusters/`, archived changes, runtime identifiers, and the encrypted signing file are unchanged. No unexpected files or ignored outputs are in the diff. Whitespace and strict OpenSpec validation passed.
