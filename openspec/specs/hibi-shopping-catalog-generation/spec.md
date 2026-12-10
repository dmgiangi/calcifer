# hibi-shopping-catalog-generation Specification

## Purpose
Generate a validated Hibi shopping catalog incrementally from a manually curated product list, preserving progress across runs.

## Requirements

### Requirement: New input rows become processing candidates

The generator SHALL read a tracked list of product names and maintain CSV state with source name, stable unique catalog key, status and completion time. The initial list and CSV SHALL include `Carrots` with key `carrots`, pending status and no completion time as the first test product. Each newly added name SHALL become eligible for processing without manual CSV edits. Completed entries SHALL NOT be processed again on a normal run. The generator SHALL reject invalid or colliding keys without overwriting a catalog product and SHALL NOT perform semantic duplicate detection.

#### Scenario: Initial pilot
- **WHEN** the generator first runs with the initial tracked input and CSV
- **THEN** `Carrots` SHALL be the first candidate and SHALL retain the key `carrots` through completion.

#### Scenario: An operator adds a product
- **WHEN** a new name is committed to the input list and the generator runs
- **THEN** the name SHALL be eligible for processing with a stable assigned key and SHALL receive CSV state when processed.

#### Scenario: A completed product is encountered again
- **WHEN** a subsequent run reads a product already recorded as completed
- **THEN** it SHALL skip generation for that product.

#### Scenario: A key collides
- **WHEN** a candidate's assigned key conflicts with an existing product or another entry
- **THEN** the generator SHALL report the conflict and SHALL NOT overwrite the existing product.

### Requirement: A single process commits each completed product

The generator SHALL require a clean Git worktree and a dedicated branch before changing files, hold an exclusive repository-wide process lock, and process at most one product at a time. It SHALL validate the complete updated bundle and commit the product assets and completed CSV state together before starting the next product. It SHALL stage only its intended files and SHALL NOT push.

#### Scenario: Another process is running
- **WHEN** a second generator attempts to run while the lock is held
- **THEN** it SHALL exit without changing the catalog or CSV.

#### Scenario: A process is interrupted before its commit
- **WHEN** interruption leaves uncommitted changes
- **THEN** a subsequent run SHALL stop on the dirty worktree, preserve those changes and identify the need for operator resolution.

#### Scenario: A product commit succeeded before interruption
- **WHEN** the generator restarts on a clean worktree after a completed product commit
- **THEN** it SHALL keep that product and continue with unfinished entries without duplicating it.

### Requirement: Generated icons and metadata pass verification

The generator SHALL use configurable OpenRouter models to produce a contract-compatible outline SVG, assess the final rendered image for recognition, and generate product metadata including Italian and English names. The default models SHALL be `openai/gpt-6.2-sol` with high reasoning effort for SVG generation, `openai/gpt-6.1-terra` for recognition without the name, and `openai/gpt-6.2-sol` with low reasoning effort for review of the rendered icon with the label and the blind report. The review SHALL decide whether to accept the icon based on visual evidence. Accepted icons SHALL receive metadata from `openai/gpt-6.1-terra` in a separate call. The generator SHALL apply the existing offline validator to the candidate bundle, use bounded attempts for failures and report items requiring attention without marking them complete. The API key SHALL be read from `SHOPPING_CATALOG_OPENROUTER_APY_KEY` and SHALL NOT be committed, logged or stored in CSV.

#### Scenario: An icon fails recognition
- **WHEN** the generated icon remains unrecognizable after the configured attempts
- **THEN** the item SHALL remain incomplete and be reported, and no completed product commit SHALL be made for it.

#### Scenario: An icon depicts a recognizable retail form
- **WHEN** the reviewer finds a visible cue that connects a familiar form to the intended product
- **THEN** the item MAY pass recognition without the blind call naming the exact product, and the decision SHALL retain the reason.

#### Scenario: An icon lacks an identifying cue
- **WHEN** the reported object is too generic to assess compatibility
- **THEN** the generator SHALL report the item for human review, preserve the reason in the local diagnostic artifacts, and leave the item pending.

#### Scenario: Generated metadata violates the bundle contract
- **WHEN** the candidate fails offline validation
- **THEN** the generator SHALL NOT commit that product as completed.

#### Scenario: The API key is missing
- **WHEN** `SHOPPING_CATALOG_OPENROUTER_APY_KEY` is absent or empty
- **THEN** the generator SHALL report the missing configuration and SHALL NOT make an OpenRouter request.

### Requirement: Generated quick quantities fit the product

Each generated product SHALL have at most six distinct quick quantities, ordered by usefulness and expressed only in the existing `piece` and `gram` units. The generator SHALL allow fewer than six or none when additional quantities would be inappropriate, and SHALL NOT invent quantities merely to fill the available slots.

#### Scenario: A product needs fewer than six presets
- **WHEN** only three suitable quantities are generated for a product
- **THEN** the product SHALL retain those three without padding the list.

#### Scenario: Presets exceed the limit or repeat a quantity
- **WHEN** generated metadata contains more than six presets or repeats the same amount and unit
- **THEN** the generator SHALL reject the metadata or request a correction before marking the product complete.
