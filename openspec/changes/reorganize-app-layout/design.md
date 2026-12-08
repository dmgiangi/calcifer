# Design

## Context

See `proposal.md` for the motivation and path mapping. All five source trees are tracked in this repository; they are not Git submodules. `app/hibi/` already exists locally and was empty during exploration. The Hibi Gradle integration builds the Rust issuer and backend from explicit repository-relative paths. The authorization-server workflows refer to the current crate root for filtering, tests, and build inputs; the Hibi publication workflow builds from the backend directory. Some local tools and tests derive the repository root by walking up a fixed number of directories.

## Goals / Non-Goals

**Goals:**
- Move each project as a unit and update path consumers together, so a fresh checkout works without compatibility paths or manual fixes.
- Preserve current build entry points, CI behavior, container build contexts, and runtime identities. Distinguish the source tree from the `clusters/` tree when updating references.
- Keep the relocation reviewable without mixing it with active Hibi feature changes or exposing local signing material.

**Non-Goals:**
- No Cargo workspace, unified Gradle build, tooling redesign, or dependency changes.
- No Kubernetes or Flux path changes, image promotions, credential or signing changes, device flashing, or other live operations.
- No rewriting archived OpenSpec records or removing historical references that describe the old layout rather than instructing a current workflow.

## Decisions

1. **Move whole project roots with the path fixes in one reviewable change.** Preserve each project's relative internal layout, manifests, and identifiers. Use the destinations in the proposal and do not leave aliases. Splitting the move from the consumer updates would leave an intermediate revision where CI and local builds reference missing directories; compatibility symlinks would obscure missed consumers.
2. **Distinguish project roots from the repository root.** Keep project-relative lookups local. Update repository-relative callers in CI and Gradle, and review scripts and tests that assume a fixed parent depth, especially in `therment`, `update`, and the Rust GitOps test helpers. Where a lookup genuinely needs the checkout root, prefer the existing root-discovery convention or a narrow lookup using a stable repository marker; keep the change local rather than adding shared tooling. Do not replace runtime strings, image names, or paths under `clusters/` just because they share a project name.
3. **Keep path-sensitive local configuration explicit.** Update root-anchored ignore entries and review any applicable encryption path rules. Preserve tracked encrypted files as-is. Do not stage ignored build outputs, local configuration, or plaintext signing material; protect existing local files and review any path collisions before moving a directory. Update runnable instructions in current docs and any actionable paths in active OpenSpec work; do not rewrite archived changes.
4. **Verify build and release wiring without releasing.** Exercise focused checks from the new roots and verify workflow filters, working directories, cache keys, container inputs, and artifact paths without dispatching a publication workflow. If the documented disposable emulators and local services are available, run Hibi's Gradle integration to verify that it finds and starts both Rust projects. Build-only checks do not substitute for emulator coverage; report any unavailable prerequisites.

## Risks / Trade-offs

- **Concurrent Hibi work could be mixed into the relocation** → Inspect tracked, staged, untracked, and ignored entries by path only. Use a clean baseline containing the intended prerequisite changes, or coordinate with the user before touching dirty source paths. Do not reset, stash, overwrite, or stage unrelated work on the user's behalf.
- **Deeper nesting can break tests or scripts that use parent counts without mentioning an old path** → Review root discovery and run existing tests or documented read-only commands from the new roots. Check the staged diff by file status to identify unintended edits or additions.
- **CI may appear green if a stale path filter stops triggering** → Verify trigger globs explicitly in addition to build inputs and validate from a clean checkout rather than relying on cached local state.
- **External checkouts and IDE setups must adjust their paths** → Document the mapping; leave project and runtime identifiers stable so only the checkout paths need to change.

## Migration Plan

1. Confirm source state and target availability. Coordinate with active Hibi work before touching the affected directories.
2. Relocate the projects and update path consumers in the same change. Run the checks from their new locations and verify the diff leaves `clusters/` untouched.
3. If rollback is needed after landing, revert the relocation and path updates together after coordinating with any newer work that uses the new layout. No cluster, device, or data rollback is needed.
