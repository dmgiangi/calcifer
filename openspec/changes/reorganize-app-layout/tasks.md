# Tasks

## 1. Prepare and relocate

- [ ] 1.1 Inspect staged, unstaged, untracked, and ignored entries for the five source trees by path only. Confirm destinations are free of conflicts and agree on a clean baseline if Hibi work is still in progress; verify that no unrelated work needs to be overwritten, moved, or staged.
- [ ] 1.2 Move the five project roots to the destinations in `proposal.md`. Verify the Cargo manifests, Gradle wrapper/settings, Python project manifest, and firmware project files exist in the expected new roots and no old project roots remain.

## 2. Update path consumers

- [ ] 2.1 Update authorization-server and Hibi backend GitHub Actions source paths, including any path filters, working directories, caches, Docker inputs, and artifact paths. Review each path against the relocated file or directory and validate the workflow definitions locally without dispatching publication or promotion.
- [ ] 2.2 Update Hibi's Gradle integration paths and review checkout-root discovery in the relocated projects, including authorization-server GitOps/runtime-image checks, `therment` OTA tooling, and `update` inventory and tests. Verify each lookup targets the intended project or the unchanged `clusters/` tree rather than relying on the previous directory depth.
- [ ] 2.3 Update path-sensitive ignore rules and review applicable SOPS rules. Use `git check-ignore` on representative generated and local-only paths and verify tracked encrypted files are unchanged apart from relocation, without decrypting or displaying their contents.
- [ ] 2.4 Update current runnable commands and source links in developer and operator docs, including actionable references in active OpenSpec changes if present. Search for stale source paths in current consumers; leave historical references and unrelated cluster paths intact.

## 3. Verify the migrated checkout

- [ ] 3.1 Run focused Cargo checks for authorization-server and Hibi backend, the `update` test suite including inventory path coverage, and `therment` local OTA tooling tests and available offline firmware build checks from their new locations. Record results and any missing prerequisites; do not flash devices or contact deployed services.
- [ ] 3.2 Verify the documented Gradle build entry points from `app/hibi/android`. Run the real-service integration with the documented disposable emulators when available to confirm it builds and starts both relocated Rust services; report emulator coverage separately from build-only checks.
- [ ] 3.3 Review the final diff for the expected moves and path updates only, check that `clusters/` and runtime identifiers are unchanged, and confirm no ignored outputs or credentials were added. Record the checks that passed, failed, or could not run.
