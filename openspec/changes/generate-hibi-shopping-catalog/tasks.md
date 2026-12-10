# Tasks

## 1. Input and Python module

- [x] 1.1 Set up the catalog as a uv-managed Python module without breaking the existing standalone validator command; verify uv setup and the existing validator tests.
- [x] 1.2 Create a tracked one-name-per-line input containing `Carrots` and a documented CSV with `Carrots,carrots,pending` and an empty completion time; verify the seeded candidate and that subsequent added lines become candidates without editing CSV.
- [x] 1.3 Implement stable key assignment and CSV parsing with collision handling, no semantic deduplication and skip of completed entries; verify new input, existing IDs, duplicate keys and reruns with focused tests.

## 2. Generation and product checkpoints

- [x] 2.1 Implement configurable OpenRouter SVG calls defaulting to `openai/gpt-6.2-sol` with the editorial prompt and high reasoning effort, a labeled preview review defaulting to `openai/gpt-6.2-sol` with low reasoning effort, and blind recognition and metadata calls defaulting to `openai/gpt-6.1-terra`, bounded retries and the exact `SHOPPING_CATALOG_OPENROUTER_APY_KEY` environment variable; exercise missing keys, responses, errors and redaction using mocked API tests.
- [x] 2.2 Render and check SVG candidates, generate Italian and English metadata with zero to six distinct appropriate quantity presets, and validate a temporary full bundle using the existing validator; test malformed, unrecognizable and invalid candidates, excess and repeated quantities, and fewer than six presets.
- [x] 2.3 Enforce clean worktree, dedicated branch and repository-wide singleton lock; test dirty, untracked, wrong-branch and concurrent execution without modifying user files.
- [x] 2.4 Serialize work and commit only the validated product assets and completed CSV state together; test interrupted writes, failed commits, clean restarts, scope of staging and idempotent reruns in a disposable Git repository.
- [x] 2.5 Document setup, model configuration, costs, input commits, run command and dirty-worktree recovery; verify instructions with an isolated dry run.
- [x] 2.6 Process `Carrots` first with the actual configurable models, inspect the final SVG, recognition, translations, quantity presets and committed CSV state; record model IDs and quality, and stop before bulk generation if the pilot cannot reliably satisfy the SVG contract.
- [ ] 2.7 After the pilot, add the curated scratch list without duplicating `Carrots`. Record the validated product commits and failures at the requested stopping point, keep the remaining input eligible for later generation, and verify the release bundle offline.

## 3. Unified catalog revision and backend release

- [ ] 3.1 Complete or coordinate with `release-hibi-backend-shopping-catalog` prerequisites, establish the verified published baseline, preserve its required history, and assign one higher revision to the completed selection; verify with the real packer and published-manifest comparison.
- [ ] 3.2 Run the existing backend, package and integration checks for the exact release candidate, including the required recovery and backup evidence; record commands, results and candidate identity.
- [ ] 3.3 Complete the runbook's production approval and activation gates, publish the backend image and deploy the exact verified digest to calcifer-cloud; record rollout, readiness, manifest and asset checks. If a gate is unmet, leave this task open and report the blocker.

## 4. Frontend review

- [ ] 4.1 After backend release, review the actual Android shopping frontend against the released revision, including catalog loading, icon and locale display, search, update behavior and the intended up-to-two-row, three-column quantity layout where implemented; record evidence, gaps and any follow-up, distinguishing unsupported behavior from tested behavior.
