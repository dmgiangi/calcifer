# Carrots pilot

The OpenRouter pilot used `google/gemini-3.1-flash-lite` for SVG generation and `openai/gpt-5.4-mini` for recognition and metadata evaluation. The initial run did not complete. A diagnostic request showed that the recognition model saw a dark image without visible details because the preview had a transparent background. The renderer was changed to produce a white background; an offline test checks this behavior.

After the rendering fix, all three configured attempts returned `Icon not recognized as the intended product`. The generator left `Carrots` pending and did not update or commit its assets. The configured models have therefore not passed the pilot, and bulk generation must not start until the icon generation approach is improved and the pilot passes.

The offline suite ran with the real API key removed from the environment and network access mocked; all 20 tests passed. Real pilot and diagnostic requests did contact OpenRouter and may have consumed credits.
