# Keep rules shipped with :ai-core; R8 of the consuming app applies them automatically.

# :ai-core creates model runtimes (:ai-litert, :ai-llamacpp) by REFLECTION from their name
# (`LITERT_ENGINE_FACTORY`, `LLAMACPP_ENGINE_FACTORY` in :ai-engine; `loadEngineFactory`), whether
# they are bundled in the app (`BundledLiteRtRuntime`) or live in an on-demand Google Play module
# (`PlayLiteRtRuntime` in :ai-play-delivery; R8 processes the base and feature modules together).
# Without these rules R8 would rename or drop the classes and the model would fail after download.
-keep class eu.tintera.ai.litert.LiteRtEngineFactory { public <init>(); }
-keep class eu.tintera.ai.llamacpp.LlamaCppEngineFactory { public <init>(); }
