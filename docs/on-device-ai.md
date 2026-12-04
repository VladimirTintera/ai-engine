# On-device AI — overview

A short English digest of the engineering notes. The full notes, with measurements and the
reasoning behind each decision, are in Czech in [cs/ai-v-zarizeni.md](cs/ai-v-zarizeni.md).

## Providers and routing

- `OnDeviceAi` is the only boundary the app talks to. `ModelVariant` is a sealed type:
  `GeminiNano(preview, fast)`, `Apple` and `Downloaded(model)`. `RoutingOnDeviceAi` sends each call
  to the runtime for that type. A variant carries only its own fields, so ML Kit (one client per
  variant) never gets a second client for the same Gemini Nano model.
- **The library knows runtimes, the app knows models.** The app supplies the catalog
  (`DownloadedModel`) and decides which variant handles which task. The library knows nothing about
  specific models or tasks.
- Failures are typed: `OnDeviceAiException(reason, variant, code)` with `AiFailureReason` and
  `isReportable`; no user-facing strings in the library.

## Gemini Nano (ML Kit GenAI, Android)

- System model in Android AICore: the OS downloads and updates it. Only on supported devices
  (`Unsupported` elsewhere, including the emulator).
- Inference is allowed **only for the app in the foreground** (`BACKGROUND_USE_BLOCKED` otherwise).
- `genai-prompt` 1.0.0-beta5: beta4 silently ran the stable model for part of the preview-variant
  requests.
- Structured output (`generateStructured`) only where AICore reports the feature; the text path
  stays fully supported. Response shapes are hand-written `GenerableProvider`s found through
  `ServiceLoader` (`META-INF/services` in the app); the classes Gson fills need keep rules in the app.

## Downloaded models (LiteRT-LM and llama.cpp; Android, desktop, iOS)

- `DownloadedModel` describes a file: stable `id`, `url`, `fileName`, size, `sha256`, memory needed,
  context, runtime (`ModelRuntime.LiteRt` / `LlamaCpp`). `huggingFaceUrl(repo, commit, file)` pins the
  **commit**, so the same bytes are always downloaded; a new version is a deliberate catalog change.
- Downloads go to `.part` and are renamed only once the size and SHA-256 match the catalog; a
  mismatching file is deleted and downloaded once more from scratch, then the download fails with
  `ModelIntegrityException`. Resume uses `Range` and accepts a 206 only if `Content-Range` starts at
  the resume offset; nothing beyond `sizeBytes` is written. A file placed by the iOS background
  session is checked the same way. A model file that was not verified at download (an older library
  version, a background download nobody awaited, a backup restore, a device transfer) is hashed
  once before its first load and deleted if it does not match; a `<file>.verified` marker with its
  length and modification time skips the hash on later loads. Downloads check free space first, and respect metered networks (`MeteredNetwork`). On Android
  they run in a WorkManager job (`AiModelDownloadWorker`, subclassed by the app because WorkManager
  persists the class name, and finds the model again through `Dependencies.modelById`, since the job
  keeps only its id) with a `dataSync` foreground service when the system allows it.
- Models are offered only where they can run: arm64, Android 12+, enough RAM per entry; on desktop
  llama.cpp needs AVX2 (x86_64) or dot product (arm64).
- The whole layer is common code (`commonMain` of `:ai-core`): files through kotlinx-io, HTTP behind
  `httpDownload` (`HttpURLConnection` on Android and desktop, `NSURLSession` on iOS). On iOS
  (`IosLiteRtPlatform`) models live in `Application Support/ai-models` excluded from iCloud backup,
  and only llama.cpp is available (`LinkedLiteRtRuntime` with the factory from `:ai-llamacpp-ios`).
  The file itself is transferred by a background `URLSession` (`IosModelDownloads`), so a download
  keeps going while the app is suspended or terminated by the system; the partial download is the
  system's resume data (`<file>.resume`) instead of `.part`, and the process only attaches to the
  running transfer for progress. This is the only platform-specific hook in the shared code
  (`ModelFileDownloader`, `null` on Android and desktop). "Wi-Fi only" is a second background
  session with `allowsExpensiveNetworkAccess = false`; changing the option mid-download moves the
  transfer there through resume data, and `IosMeteredNetwork` reports the "expensive" network.
- Engines are loaded lazily, unloaded after an idle period (`idleUnloadMs`), and fall back from GPU
  to CPU when GPU loading fails.

## Where runtimes come from

- `:ai-core` does not depend on any runtime nor on Google Play. The app passes a `LiteRtRuntime`
  per `ModelRuntime`:
  - `BundledLiteRtRuntime` (in `:ai-core`): the runtime is on the classpath / in the APK. Desktop,
    and Android apps distributed as standalone APKs or outside Google Play.
  - `PlayLiteRtRuntime` (optional `:ai-play-delivery`, Android): an on-demand Play Feature Delivery
    module declared by the app, see below.
- LiteRT-LM (~23 MB native library on arm64) and llama.cpp would grow the app for everyone, so an
  app from Google Play can make each runtime an **on-demand Play Feature Delivery module**.
  `PlayLiteRtRuntime` installs it together with (and before) the model, attaches to an install
  already in progress, calls `SplitCompat.install`, loads the native library with
  `SplitInstallHelper.loadLibrary` and creates the factory by reflection.
- Play can ask for user consent (`REQUIRES_USER_CONFIRMATION`); that is not an error.
  `SplitInstallConfirmations` hands the request to the app's dialog.
- Outside Google Play the install fails (`APP_NOT_OWNED`, -15). For development, install the
  feature modules together with the app; for builds distributed outside Play, bundle the runtimes
  and use `BundledLiteRtRuntime`.

## llama.cpp

- Git submodule `ai-llamacpp/llama.cpp`, pinned to release `b12170`, shallow. Bump:
  `git -C ai-llamacpp/llama.cpp fetch --depth 1 origin tag bNNNNN`, check out, commit the pointer.
- One shared library `ai_engine_llama` with llama.cpp and ggml linked statically, our bridge core
  with a small C API (`ai_engine_llama.h`, only the stable C API from `llama.h` underneath) and a
  thin JNI layer on top. iOS (`:ai-llamacpp-ios`) builds the same core as a static library without
  JNI and calls it through cinterop. No `GGML_BACKEND_DL` (split APKs keep libraries inside the
  APK), no OpenMP (an extra `libomp.so` may not be found from a split installed at run time), no
  KleidiAI (it would download sources at configure time).
- Text crosses JNI as UTF-8 bytes, not `jstring` (modified UTF-8 breaks emoji and CheckJNI).
- CPU: `armv8.2-a+dotprod+fp16` on arm64; default ggml x86_64 set (AVX2/FMA/F16C/BMI2) on desktop.
  GPU only via Metal on Apple Silicon and iOS devices (not the simulator), shaders embedded in the
  library.
- **Threads** (`CpuThreads`): generating a token is memory-bound and one slow core holds the others
  back, the prompt is compute-bound and gains from every core, so they get different counts. On
  Android generation runs on the faster cores (all but the slowest cluster, from
  `cpuinfo_max_freq`, 2–4) and the prompt on all cores (up to 8); on desktop both get half of the
  logical cores (2–8); on iOS both get cores minus two (2–4). Measured on a Unisoc T765 (2× A76 +
  6× A55): generation 25 / 20 t/s on 2 / 4 threads, prompt 74 / 108 t/s on 4 / 8 threads (Qwen3
  0.6B). ggml waits for all threads at barriers, so an app that computes something else at the same
  time (speech recognition) must keep cores free for the model; with all cores busy the prompt
  stalls for tens of seconds. With pinned cores (below) the threads come from those cores only:
  the faster ones of them generate, and when they are all alike, all of them (Gemma 4 E2B on the
  six A55 of the T765: 3.0 / 4.0 / 4.6 / 5.0 t/s on 2 / 3 / 4 / 6 threads).
- **CPU cores** (`LlmEngineConfig.cpuCores`, `LiteRtOnDeviceAi(cpuCores = …)`): the app can keep the
  model on chosen cores, e.g. the little ones while speech recognition holds the big ones. Android
  and Linux only (`sched_setaffinity`); elsewhere, and in LiteRT-LM, it is ignored. `ael_start` and
  `ael_next` pin the calling thread for the duration of the computation and then restore its mask;
  ggml (no OpenMP, no attached thread pool) creates its worker threads for every graph and they
  inherit the mask. A ggml thread pool with its own mask (`ggml_threadpool_new`) would instead pin
  the thread that creates or resumes it for good, here a coroutine pool thread shared with the rest
  of the app. A mask the system rejects (no core of the process's cpuset) is logged once and the
  model computes without it.
- **Grammar** (`LlmSampling.grammar`, `OnDeviceAi.generate(…, grammar)`): a GBNF grammar (root rule
  `root`) restricts the reply, e.g. to one command from a catalog; the model stops as soon as the
  reply is complete. Sampling works like `llama-server`: the chain without the grammar picks a token,
  the grammar checks just that token and only when it rejects it is the whole vocabulary filtered
  and the token picked again. Filtering Gemma 4's 262k-token vocabulary for every token cost
  0.3–0.8 s per command on the T765 (Gemma 4 E2B, median 1.17 → 0.84 s, on the A55 only 1.98 →
  1.15 s). `OnDeviceAi` samples at temperature 0 with a grammar (a classification should give the same
  answer twice). An invalid grammar fails in `send` before the prompt is computed. LiteRT-LM has no
  grammar in its Kotlin API and rejects it (`UnsupportedOperationException`, `supportsGrammar`
  `false`) rather than returning free text the caller does not expect.
- **No flash attention on Android CPUs**: `AUTO` turns it on and on the T765 it halves generation
  speed with ~600 tokens in context (Qwen3 0.6B 21 → 11 t/s). On x86_64 desktops it helps, on
  Metal it is the GPU's business, so both stay `AUTO`.
- **Prefix cache**: `ael_start` keeps the tokens the context already holds and decodes only what
  differs from the previous prompt (and its answer), so a system prompt or earlier turns are not
  computed again (Gemma 4 E2B on the T765: ~0.9 s instead of ~12 s for a 600-token system prompt).
  Memory that cannot drop its tail (recurrent layers, e.g. Qwen3.5) or a sliding window that has
  already forgotten positions it needs (SWA, Gemma) is cleared and the prompt computed in full —
  the same check as `llama-server` (`llama_memory_seq_pos_min` against `n_swa`). Answers do not
  depend on earlier conversations, apart from rounding in differently split batches.
- **Saved system prompt**: the computed system prompt is saved to `LlmEngineConfig.cacheDir`
  (`<model file>_<hash>.llamastate`, `llama_state_seq_save_file`) and an engine that does not hold it
  in memory (freshly loaded, or after another system prompt) loads it instead of computing it. Only
  the system prompt is saved, never the user message: its end is where the token sequences of the
  template with two different user messages part. The hash covers the system prompt, the model
  file's size and modification time and the context size. A file that cannot be read (another
  llama.cpp version, damaged) is deleted and the prompt computed and saved again; at most four
  files per model are kept (least recently used go), and `DownloadedModel.ownsCacheFile` deletes
  them with the model. Gemma 4 E2B on the Unisoc T765, ~580-token system prompt: the first request
  after loading the model takes 0.7 s instead of 8.5 s, with the same answers; the file has 9.4 MB
  (Gemma's shared and sliding-window KV; Qwen3 0.6B needs 58 MB). An app can therefore unload an
  idle model and only pay for loading the weights again (7–8 s on the T765, start it early).
- **Forgetting on logout** (`OnDeviceAi.forgetPrompts()`, `LlmEngine.forget()`): the file is keyed by
  the system prompt alone, so a user who logs in after another one gets the same file for the same
  prompt — correct, since it holds no user message. But a system prompt with the user's data (a
  name, a ward's patients) would stay on disk, and its token list gives the text back. On logout
  the app calls `forgetPrompts()`: saved system prompts of all models are deleted and the loaded
  engine forgets its context (llama.cpp: the last prompt and answer; LiteRT-LM: the prefilled base
  conversation). Models stay downloaded and loaded. Better still, keep user data out of the system
  prompt and in the message, which is never saved.

## System prompt

`OnDeviceAi.generate(variant, prompt, systemPrompt)` takes instructions that stay the same across
requests (role, command catalog, answer format) apart from the variable `prompt`.
`LlmEngine.conversation(sampling, systemPrompt)` carries them to the runtime. Both have default
implementations that put the system prompt in front of the first message, so Gemini Nano, Apple
Intelligence and custom implementations work unchanged.

- **llama.cpp** renders it with the model's chat template as a system turn and the prefix cache
  (above) does not compute it again. Not the default (text in front of the user message): models
  follow an instruction in the user message much more loosely. Gemma 4 E2B on a command set
  triggered an action for 22 % of sentences that were not commands with the instruction in the
  message, 0.4 % with a system turn. A template without a system role gets it in front of the user
  message.
- **LiteRT-LM on the CPU** computes it once: a base conversation with `systemInstruction` and
  `prefillPrefaceOnInit`, cloned for every request (`Conversation.clone`). LiteRT-LM has automatic
  prefix caching (`CachedSession`) only in its C++ core and JS API, not in Kotlin.
- **LiteRT-LM on the GPU** puts it in `systemInstruction` of every conversation and computes it
  each time. Cloning on the GPU costs more than computing again.

Gemma 4 E2B on the Unisoc T765, a ~390-token system prompt and a short command, time to the first
token from the second request on:

| Runtime | System prompt in the message | `systemPrompt` |
|---|---|---|
| llama.cpp CPU | 0.8 s | 0.8 s |
| LiteRT-LM CPU | 5.4 s | 3.1 s |
| LiteRT-LM GPU (Mali-G57) | 2.9 s | 2.9 s (11 s with a clone) |

## Gson and ML Kit

LiteRT-LM 0.19.1 pulls Gson 2.14.0, which added `JavaTimeTypeAdapters`. ML Kit's relocated Gson
looks that class up by its original name, finds the foreign one and crashes structured output with
`ClassCastException`. `:ai-litert` pins Gson `strictly 2.13.2`; the pin must be in the module that
the Play feature brings, because it is loaded into the same classloader as ML Kit.
`GsonForMlKitTest` guards it.

## Apple Intelligence (iOS 26+)

- Kotlin/Native cannot reach the Swift-only `FoundationModels`, so `:ai-core` exposes
  `OnDeviceTextModel` (an Objective-C protocol in the framework) and the app implements it in
  Swift ([../ios/AppleTextModel.swift](../ios/AppleTextModel.swift)), registered in
  `IosOnDeviceModel.model` at startup.
- Streams are snapshots (whole text so far), as `OnDeviceAi.generate` promises. Errors are mapped
  by case *name*, because iOS 27 renamed the error types. Context is 4,096 tokens.
- The simulator uses the host Mac's model; with Apple Intelligence off on the Mac, generation fails
  with `ModelManagerError` 1026.
