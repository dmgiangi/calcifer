# Carrots pilot

The OpenRouter pilot used `google/gemini-3.1-flash-lite` for SVG generation and `openai/gpt-5.4-mini` for recognition and metadata evaluation. The initial run did not complete. A diagnostic request showed that the recognition model saw a dark image without visible details because the preview had a transparent background. The renderer was changed to produce a white background; an offline test checks this behavior.

After the rendering fix, all three configured attempts returned `Icon not recognized as the intended product`. The generator left `Carrots` pending and did not update or commit its assets. The configured models have therefore not passed the pilot, and bulk generation must not start until the icon generation approach is improved and the pilot passes.

The offline suite ran with the real API key removed from the environment and network access mocked; all 20 tests passed. Real pilot and diagnostic requests did contact OpenRouter and may have consumed credits.

## Generic-prompt comparison

An improved generic prompt requested a single recognizable object, thin outline, essential details, and used the existing bread SVG only as a syntax and style example. Three generations each for Carrots used `google/gemini-3.1-flash-lite` and `openai/gpt-5.4-mini`. All six passed the SVG validator. A blind `openai/gpt-5.4-mini` vision call identified the Gemini outputs as whistle, flower bud, and bell, and the GPT outputs as carrot, shoe, and ear. Visual inspection supports the first GPT output as the clearest carrot; the other two are ambiguous. This is a small, single-product pilot; the GPT recognizer is from the same model family as one generator. The six SVGs, previews, raw recognition responses, and prompt are retained locally under the Git-ignored `.artifacts/carrots/comparison-20261210T142354Z/` directory. No candidate was added to the catalog.

## Vector and larger-model comparison

Three samples each used Recraft V4 Vector, Gemini 3.1 Pro Preview and GPT-5.4, with blind recognition by Gemini 3.5 Flash. Recraft: three recognized as carrots but all three fail the bundle validator; their SVGs contain C2PA metadata, transforms and filled paths outside the allowed dialect. GPT-5.4: three valid SVGs, all recognized as carrots. Gemini: an initial request was interrupted after a long wait; three responses at a 2048-token limit were truncated by reasoning. Three retries with an 8192-token limit produced one directly valid SVG identified as sugarcane and two SVGs wrapped in Markdown fences, both valid after extracting the SVG and recognized as carrots. Originals were preserved. Model judgment shares a provider family with the Gemini generator; visual review and the single-product sample limit conclusions.

The recorded generation charges for completed requests total approximately $0.51, excluding the interrupted request and vision calls. Prompts, SVGs, previews, responses, usage and the comparison sheet remain in `.artifacts/carrots/comparison-pro-20261210T142853Z/`, which Git ignores. The experiment did not modify the catalog.

## Mockup-informed prompt and model comparison

The Hibi mockups use a standalone monochrome outline above the product label. The loaf has a recognizable outer shape, a uniform rounded stroke, and a few short identifying marks with open space around them. The revised prompt asks the model to choose a recognizable everyday form and viewpoint from the product name alone. It uses the catalog loaf as a reference for visual weight and density, and fixes the viewport and stroke at 24 px and 1.6 units with `currentColor`.

One attempt per model and product used the same prompt, a request for low reasoning effort and a 3072-token limit. The twelve SVGs passed the catalog validator directly. Gemini 3.5 Flash saw a 96 px preview without the name or generator identity. The comparison sheet also includes 24 px renders for visual inspection.

| Generator | Carrots | Milk | Laundry detergent | Generation charges for three |
| --- | --- | --- | --- | ---: |
| GPT-5.4 | Carrot | Gable-top carton | Scale weight | $0.06052 |
| GPT-6.1 Terra | Carrot | Milk carton | Liquid jug | $0.00819 |
| GPT-6.2 Sol | Carrot | Milk carton | Detergent jug | $0.01126 |
| Kimi K3.1 Pro | Carrot | Milk carton | Bottle | $0.03976 |

Sol led this sample in recognition and had the shortest median generation time (4.95 seconds). Terra had the lowest generation cost. These results cover a single attempt on each of three items. OpenRouter routed the models to different providers, so the recorded prices describe this run. Total generation cost was $0.11973 and recognition cost was $0.03505. The prompt template, comparison sheet, SVGs and individual responses are under `.artifacts/mockup-model-pilot-20261210T144321Z/`. The experiment did not add products or set generator defaults.

## Sol reasoning effort and editorial style

GPT-6.2 Sol generated carrots, milk and laundry detergent once each at high reasoning effort with the previous prompt, then once each at high effort with a revised prompt. The revised prompt keeps the same SVG constraints and describes a small editorial ink drawing for a recipe index. It asks for a clean silhouette, generous spacing, a longest dimension of roughly 16–19 units on the 24-unit canvas and up to three useful identifying marks. The product name remains the only variable. All three groups used the same OpenAI route, a 3072-token limit and omitted temperature. Gemini 3.5 Flash reviewed the rendered thumbnails without labels.

| Prompt and effort | Valid and recognized | Generation charges for three | Median generation time |
| --- | ---: | ---: | ---: |
| Previous, low (earlier run) | 3/3 | $0.01126 | 4.95 s |
| Previous, high | 3/3 | $0.03180 | 17.47 s |
| Editorial, high | 3/3 | $0.03102 | 14.28 s |

The editorial milk carton simplifies its top edge. The carrot and detergent jug are visually close to their counterparts from the previous prompt at high effort. All six new SVGs passed validation directly. With one result per product and configuration, the experiment demonstrated no recognition improvement from higher effort. The two high-effort runs charged $0.07974 including recognition. Both prompt templates, outputs, usage and the 96 and 24 px comparison sheet are under `.artifacts/sol-high-style-pilot/`.

## Terra for recognition and metadata

GPT-6.1 Terra handled blind visual recognition, then assessed the recognition result and generated metadata in a separate call. The test reused the three editorial Sol SVGs and ran the generator's candidate validation on temporary bundles. All six OpenRouter calls used the OpenAI route with the endpoint's default effort. Total cost was $0.005888.

| Product | Visual response | Metadata decision | Outcome |
| --- | --- | --- | --- |
| Carrots | Carrot | Accepted | Valid bundle with `Carote` / `Carrots` and four presets |
| Milk | Liquid carton | Rejected | Correct bilingual names returned, but no candidate bundle accepted |
| Laundry detergent | Liquid jug | Accepted | Valid bundle with `Detersivo per bucato` / `Laundry detergent` and two presets |

The recognition response was generic for both containers. Terra treated a generic jug as sufficient evidence for detergent and a generic carton as insufficient evidence for milk. This run covers one icon per product. Responses and costs are in `.artifacts/terra-roles-pilot-20261210T150035Z/`. No catalog assets or processing rows changed.

## Recognition decisions with written reasons

The next pilot reused the three editorial SVGs and added two controls. Terra identified the carrot and milk carton directly, accepted the detergent jug as a familiar retail form with visible cues, rejected the unrelated icon previously called a paperclip, and sent the generic bottle for human review. The three accepted candidates passed bundle validation.

To isolate the decision from variability in vision, the pilot replayed the previous blind descriptions for milk and detergent. Terra accepted the jug with a handle and liquid line. It sent the carton described as a generic liquid carton with a droplet for review. In the new end-to-end run, milk passed because the blind call named a milk carton. Under the new rubric, the older result moves from rejection to review.

The ten calls for the five images plus two metadata replay calls cost $0.017323. The images, recognition responses, decisions and reasons are in `.artifacts/terra-recognition-pilot-20261210T150750Z/`. No catalog assets or processing rows changed.

## Committed Carrots pilot

The normal CLI on the catalog branch processed `Carrots` on the first attempt using GPT-6.2 Sol with the editorial prompt and high reasoning effort for SVG generation, and GPT-6.1 Terra for blind recognition and metadata. The preview shows a tapered root and leafy greens, and Terra identified it as a carrot. The validated catalog adds `Carote` and `Carrots`, with presets for 1 piece, 3 pieces, 500 g, and 1000 g. Commit `7125ecd` contains the icon, both locales, the product record and the completed CSV row. The 23 offline tests passed after the commit. The run artifacts are under `.artifacts/carrots/attempt-0vjg_n8c/`.

## First curated batch checkpoint

The curated list contains 366 candidates including Carrots. Apples passed recognition and was committed as `7a6b4cb`. All three Apricot attempts were identified as peaches. The three Artichokes attempts were identified as broccoli, a leaf, and a flame. The first two Asparagus attempts were also rejected. The run stopped during its third attempt, before the remainder of the list. The repeated SVGs from each product were visually similar even after rejection. Carrots and Apples are completed in the CSV. The remaining items are eligible for a later run. The log and previews are in `.artifacts/curated-batch.log` and `.artifacts/early-batch-rejections.png`.

The published `0.1.0-android-localization.3` predecessor resolved to `sha256:b818c33f617c5ae3eb37c8acb86754cae14c33f0fe0a93de337e53d08ecc63d1`. Its revision 1 manifest and four assets were verified against their digests. The disposable recovery rehearsal passed for the published predecessor. A provisional local package built from `7a6b4cb` kept the exact revision 1 manifest and added a revision 2 manifest. The local image smoke passed with that partial catalog. This evidence does not substitute for checks on the final batch or a fresh production restore.

## Thinner editorial stroke and optional grouping

The prompt specified a 1.3-unit stroke and allowed two or three items when a familiar arrangement helps recognition. The three SVGs passed structural validation. Sol chose a single item in each case. Terra recognized asparagus without a label and its bundle passed. Terra identified the other two as a peach and a leaf. In a separate diagnostic call with the image and label, Terra found the apricot and artichoke compatible, with a peach and a lotus listed as plausible alternatives. The same labeled check rejected a carrot presented as asparagus. The contextual verdicts did not override the production gate. The thirteen calls cost $0.057502. The results and comparison are in `.artifacts/thin-stroke-pilot-20261210T152902Z/`.

A feedback-guided redraw changed the apricot to a cut fruit, which Terra identified as a washer without the label. Terra identified the revised artichoke as a tree. The feedback did not improve blind recognition on these two samples and is not part of the production prompt. The eight calls cost $0.043907. The comparison and both retries are in `.artifacts/thin-stroke-feedback-pilot-20261210T153719Z/`.

## Sol reviews the icon with its label

GPT-6.2 Sol with low reasoning effort reviewed the three initial thin-stroke SVGs, both feedback-guided SVGs and the unrelated carrot control. It accepted the original apricot, both artichokes and the asparagus, and rejected the cut apricot and the carrot labeled as asparagus. The six calls cost $0.009004.

The generator now routes the unlabeled preview to Terra, then sends the same preview, expected label and blind observation to Sol for the decision. Terra generates the product metadata after acceptance. Replaying the three initial SVGs through the new pipeline validated the apricot and artichokes as compatible and asparagus as recognizable. The mislabeled carrot was rejected before metadata generation. The eleven calls cost $0.015756. Results are in `.artifacts/sol-contextual-review-20261210T153940Z/` and `.artifacts/sol-reviewed-pipeline-20261210T154124Z/`. No experiment products were added to the catalog.

## Curated batch and revision 2 source

The operator stopped generation at the last clean checkpoint. 37 additions were accepted and committed. The remaining 329 names stay eligible for a later run. Grapefruit exhausted its three attempts; Lime was interrupted during a request. The offline validator passed. The source preserves revision 1 byte for byte from the verified published `.3` image. The packer accepted the history and one new revision 2 manifest with SHA-256 `a11e44e1c8e68019d8c5daef6ad374e935af235d62ca840cbdaa723b1a879264`. The workflow source selects image version `0.1.0-android-localization.4`. The per-item batch log and summary are retained under `.artifacts/`.

## Revision 2 release and Android review

The full catalog preflight and `tests/hibi_shopping_catalog_integration.py` passed on source `2166e05f389e411c0de6917e7d7289c01644ec8b`. The local image smoke tested `sha256:8f2532d58c3a77acad1f295b42951b3097bbd479954d013910fba7e9b7657c14` with the same revision 2 manifest (`a11e44e1c8e68019d8c5daef6ad374e935af235d62ca840cbdaa723b1a879264`). The disposable predecessor rehearsal covered maintenance, database fencing, and forward recovery. The staged and published images also passed a serial upgrade from the pinned predecessor in isolated PostgreSQL (`hibi-catalog-warm-upgrade.sh` in the local release workspace), retaining SQLx 1–5 and the original lookup while registering both revisions and all asset references. The Cloud backup snapshot `c1fa8fb316175dea08184d14fdba840f981fc0b06d3216aa3a05a5057ccc4fa6` passed checksum verification and isolated restoration at 2026-12-10T16:02:07.998776+00:00. The read-only role and restore checks covered SQLx 1–5, Shopping, archive, revision 1 lookup, and its four asset rows. Temporary restore resources were removed.

The [publication workflow](https://github.com/dmgiangi/calcifer/actions/runs/48591613189) built and smoke-tested the exact published image `ghcr.io/dmgiangi/hibi-backend@sha256:99cc828d2e5e73f8a1595ceb470a144eefe2f0236f10811ff37a1f5aef05a293`. Anonymous registry inspection confirmed linux/amd64 and source `2166e05f389e411c0de6917e7d7289c01644ec8b`. Both packaged manifests and every object matched the locally tested package. On calcifer-cloud, commits `dca9b8b121880fa731aaf6d3f1d0e7122465aa07`, `c703bc0685358a854b0e4a9d43e4b66a4237cc3b`, `d34f87ca92c67a7d720778828050e4dbe734533f`, and `e247b8bbe7c1257e36695e74dc063aa8f1d6ff49` fenced Shopping, drained the predecessor, deployed the digest, and reopened the original route. One pod passed startup and served the new catalog before reopening. Anonymous HTTPS served the exact revision 2 manifest, a bodyless 304 for the current ETag, a 200 for the predecessor ETag, and all 44 distinct historical and current assets with their hashes, media types, and immutable caching. Localization, the GET-only discovery route and protected Shopping returned the expected responses.

The post-release source review found that Android Shopping uses free-text product and quantity fields in `HibiShoppingScreen.kt`. Catalog discovery, product icon and locale rendering, search, update behavior, and the two-row quantity presets are unsupported in the current frontend. The public Italian and English app-localization responses matched the source files. After rollout, all six existing `HibiShoppingTest` instrumentation tests passed on a new Android 16 AVD in airplane mode, using fixture transport for the existing cart and free-text item contract. The Android tests cover the existing Shopping behavior. The catalog UI review is based on the source and released HTTPS contract.
