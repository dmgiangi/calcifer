# Design

## Context

The v1 bundle and validator are in `app/hibi/shopping-catalog`. Icons are restricted outline SVG paths, not raster images. The backend packer retains published manifests and permits at most one new revision per image. The active `release-hibi-backend-shopping-catalog` change owns the existing first-release and Cloud activation gates.

## Goals / Non-Goals

**Goals:** Resume safely at product boundaries; keep each completed product and its CSV state together in Git; release one verified backend catalog revision; review Android last.

**Non-Goals:** Automatic semantic deduplication, deployment to calcifer-home, or an implied frontend release. The existing bundle wire format and standalone validator remain compatible.

## Decisions

1. **Input and state.** Start with a tracked UTF-8 text list containing `Carrots` and a tracked CSV containing its preassigned key `carrots`, status `pending` and an empty completion time. Use this single item as the first end-to-end pilot; after evaluating it, add the user's current curated scratch list to the tracked input, avoiding a second `Carrots` row. A tracked CSV holds the source name, stable kebab-case product key, status and completion time. New lines are discovered each run. Input additions must first be committed on the dedicated branch because startup requires a clean worktree. Assign a key when taking an unregistered row; retain it across retries. Reject invalid or colliding keys and report them without overwriting existing IDs; do not identify semantic duplicates. Renames are new entries; deletion does not delete assets. Avoid batching uncommitted pending rows: derive pending work from the input list and add/update its CSV row as part of the corresponding product commit.

2. **Singleton and Git checkpoint.** Require a clean worktree including untracked files, a dedicated non-default branch, and a process lock shared across worktrees of the repository. Hold the lock throughout the run; an OS-held lock releases on exit or crash. Process serially and explicitly stage only intended paths. Each successful commit includes its CSV completion and all changed catalog assets; never push automatically. A crash or failed commit can leave a dirty worktree: stop and instruct the operator to inspect and explicitly restore or finish those changes, without automatic cleanup. Once clean, rerunning skips committed completed entries. Git does not make file writes atomic; the commit is the durable product checkpoint. API calls may be repeated after interruption.

3. **Model pipeline.** Use OpenRouter with separately configurable model IDs and structured responses where supported. Default to `openai/gpt-6.2-sol` with high reasoning effort and the mockup-based editorial prompt to generate SVG markup and `openai/gpt-6.1-terra` for visual recognition without a suggested answer and for metadata after review. These are pilot defaults, not proven quality guarantees: test representative products for recognizable icons, compliant SVG and accurate metadata before bulk generation. Reject malformed SVG deterministically using the existing validator; run recognition on the final rendered SVG. If the pilot cannot reliably produce compatible icons, stop and revisit the approach before bulk generation. Prepare and validate each candidate outside the worktree so failed attempts leave it clean. Limit retries; report failures and continue with other rows without marking failed work complete; retry them on the next run. Generate localized names, aliases and optional quantity presets under the v1 contract, and validate the entire candidate before committing. Read the credential exclusively from `SHOPPING_CATALOG_OPENROUTER_APY_KEY` (spelling intentional); fail clearly if missing or empty, and never write it to Git, logs or CSV. Model judgment is probabilistic; the validator checks syntax, not semantic quality.

   The editorial prompt requests a 1.3-unit rounded stroke on the 24-unit canvas. It allows a group of two or three items when the arrangement adds an identifying cue. The source name is the only input supplied by the operator.

   A separate GPT-6.2 Sol call with low reasoning effort reviews the preview with the expected product label and Terra's blind recognition report. It accepts a direct match or an icon supported by a visible cue, then Terra generates metadata. The reviewer records the reason, the generator retries incompatible icons within the attempt limit, and items without enough evidence remain pending for human review.

4. **Revision and release.** Product commits accumulate a single candidate; do not increment the revision per product. Preserve exact published snapshots and select one new higher revision based on the verified published image chain. Package and test against that baseline, including the existing first-release rules. Satisfy the active release change's backup, recovery, release evidence, approval and Cloud fence gates; publish and deploy using its runbook, recording image digest and verification. Never treat a Git commit or a local candidate as a production publication. Roll back or recover using that runbook and immutable revisions.

   For this release, freeze the candidate at the operator's requested stopping point. Leave the remaining names in the tracked input for later generation. The completion CSV and published bundle reflect the committed selection.

For generated metadata, request zero to six useful, nonduplicate quick quantities per product, ordered by usefulness, using only the v1 `piece` and `gram` units. Never invent presets to fill six slots. This is a generator constraint; the existing bundle format is not changed. The final Android review checks the intended three-column, up-to-two-row presentation and records any implementation gap.

5. **Frontend review.** After backend release, inspect Android's actual catalog support, verify behavior against the released revision where possible, and document evidence, gaps and needed follow-up. Do not assume catalog consumption already exists. A frontend implementation or release requires a separately agreed scope if review discovers missing functionality.

## Risks / Trade-offs

- [Recognition and translations can be wrong] → Pilot representative products, record decisions, bound retries, and review results.
- [Crash leaves uncommitted files] → Stop on dirty worktree; preserve them for explicit inspection instead of destructive reset.
- [Large list produces many commits and API costs] → Process serially, configure models and retry limits, and document expected cost and invocation.
- [Production release is gated by external state] → Track its prerequisites and report blocked activation rather than claiming completion.
