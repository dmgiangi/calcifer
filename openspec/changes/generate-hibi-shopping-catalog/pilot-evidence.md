# Carrots pilot

The OpenRouter pilot used `google/gemini-3.1-flash-lite` for SVG generation and `openai/gpt-5.4-mini` for recognition and metadata evaluation. The initial run did not complete. A diagnostic request showed that the recognition model saw a dark image without visible details because the preview had a transparent background. The renderer was changed to produce a white background; an offline test checks this behavior.

After the rendering fix, all three configured attempts returned `Icon not recognized as the intended product`. The generator left `Carrots` pending and did not update or commit its assets. The configured models have therefore not passed the pilot, and bulk generation must not start until the icon generation approach is improved and the pilot passes.

The offline suite ran with the real API key removed from the environment and network access mocked; all 20 tests passed. Real pilot and diagnostic requests did contact OpenRouter and may have consumed credits.

## Generic-prompt comparison

An improved generic prompt requested a single recognizable object, thin outline, essential details, and used the existing bread SVG only as a syntax and style example. Three generations each for Carrots used `google/gemini-3.1-flash-lite` and `openai/gpt-5.4-mini`. All six passed the SVG validator. A blind `openai/gpt-5.4-mini` vision call identified the Gemini outputs as whistle, flower bud, and bell, and the GPT outputs as carrot, shoe, and ear. Visual inspection supports the first GPT output as the clearest carrot; the other two are ambiguous. This is a small, single-product pilot; the GPT recognizer is from the same model family as one generator. The six SVGs, previews, raw recognition responses, and prompt are retained locally under the Git-ignored `.artifacts/carrots/comparison-20261210T142354Z/` directory. No candidate was added to the catalog.
