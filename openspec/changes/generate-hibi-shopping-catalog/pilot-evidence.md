# Carrots pilot

The OpenRouter pilot used `google/gemini-3.1-flash-lite` for SVG generation and `openai/gpt-5.4-mini` for recognition and metadata evaluation. The initial run did not complete. A diagnostic request showed that the recognition model saw a dark image without visible details because the preview had a transparent background. The renderer was changed to produce a white background; an offline test checks this behavior.

After the rendering fix, all three configured attempts returned `Icon not recognized as the intended product`. The generator left `Carrots` pending and did not update or commit its assets. The configured models have therefore not passed the pilot, and bulk generation must not start until the icon generation approach is improved and the pilot passes.

The offline suite ran with the real API key removed from the environment and network access mocked; all 20 tests passed. Real pilot and diagnostic requests did contact OpenRouter and may have consumed credits.

## Generic-prompt comparison

An improved generic prompt requested a single recognizable object, thin outline, essential details, and used the existing bread SVG only as a syntax and style example. Three generations each for Carrots used `google/gemini-3.1-flash-lite` and `openai/gpt-5.4-mini`. All six passed the SVG validator. A blind `openai/gpt-5.4-mini` vision call identified the Gemini outputs as whistle, flower bud, and bell, and the GPT outputs as carrot, shoe, and ear. Visual inspection supports the first GPT output as the clearest carrot; the other two are ambiguous. This is a small, single-product pilot; the GPT recognizer is from the same model family as one generator. The six SVGs, previews, raw recognition responses, and prompt are retained locally under the Git-ignored `.artifacts/carrots/comparison-20261210T142354Z/` directory. No candidate was added to the catalog.

## Vector and larger-model comparison

Three samples each used Recraft V4 Vector, Gemini 3.1 Pro Preview and GPT-5.4, with blind recognition by Gemini 3.5 Flash. Recraft: three recognized as carrots but all three fail the bundle validator; their SVGs contain C2PA metadata, transforms and filled paths outside the allowed dialect. GPT-5.4: three valid SVGs, all recognized as carrots. Gemini: an initial request was interrupted after a long wait; three responses at a 2048-token limit were truncated by reasoning. Three retries with an 8192-token limit produced one directly valid SVG identified as sugarcane and two SVGs wrapped in Markdown fences, both valid after extracting the SVG and recognized as carrots. Originals were preserved. Model judgment shares a provider family with the Gemini generator; visual review and the single-product sample limit conclusions.

The recorded generation charges for completed requests total approximately $0.51, excluding the interrupted request and vision calls. Prompts, SVGs, previews, responses, usage and the comparison sheet remain in `.artifacts/carrots/comparison-pro-20261210T142853Z/`, which Git ignores. The experiment did not modify the catalog.
