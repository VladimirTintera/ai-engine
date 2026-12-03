package eu.tintera.ai.litert

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import eu.tintera.ai.engine.LlmBackend
import eu.tintera.ai.engine.LlmContent
import eu.tintera.ai.engine.LlmConversation
import eu.tintera.ai.engine.LlmEngine
import eu.tintera.ai.engine.LlmEngineConfig
import eu.tintera.ai.engine.LlmEngineFactory
import eu.tintera.ai.engine.LlmSampling
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * LiteRT-LM za rozhraním [LlmEngineFactory]. Jen překlad typů; co s enginem dělat (výběr
 * backendu, uvolňování, stahování modelu), řeší aplikace (`LiteRtOnDeviceAi`).
 *
 * Vytváří se reflexí podle jména ([eu.tintera.ai.engine.LITERT_ENGINE_FACTORY]), proto
 * veřejný konstruktor bez parametrů.
 */
class LiteRtEngineFactory : LlmEngineFactory {

    override fun open(config: LlmEngineConfig): LlmEngine {
        val backend = config.backend.toLiteRt()
        val engine = Engine(
            EngineConfig(
                modelPath = config.modelPath,
                backend = backend,
                // Obraz počítá týž backend jako text (Gallery: GPU, když jde).
                visionBackend = if (config.vision) backend else null,
                // Zvuk jen na CPU — pro Gemmu 3n „must be CPU" i v Gallery.
                audioBackend = if (config.audio) Backend.CPU() else null,
                maxNumImages = if (config.vision) 1 else null,
                maxNumTokens = config.maxNumTokens,
                cacheDir = config.cacheDir,
            ),
        )
        engine.initialize()
        return LiteRtEngine(engine, cloneSystemPrompt = config.backend == LlmBackend.Cpu)
    }

    private fun LlmBackend.toLiteRt(): Backend = when (this) {
        LlmBackend.Gpu -> Backend.GPU()
        LlmBackend.Cpu -> Backend.CPU()
    }
}

/**
 * Systémový prompt jde do `systemInstruction` konverzace. Na CPU ([cloneSystemPrompt]) se spočítá
 * jednou: základní konverzace se založí s `prefillPrefaceOnInit`, takže preface (šablona
 * a systémový prompt) jde do KV keše hned, a každý dotaz dostane její klon (`Conversation.clone`,
 * kopie historie i KV keše). Dotaz pak počítá jen svou zprávu. LiteRT-LM automatickou prefix
 * cache v API pro Kotlin nemá (`CachedSession` je jen v jádře a v JS), proto ručně.
 *
 * **Na GPU se neklonuje**, systémový prompt se počítá s každou konverzací znovu. Klon tam je dražší
 * než nový výpočet. Gemma 4 E2B, ~390 tokenů systémového promptu, krátký dotaz, Unisoc T765
 * (Mali-G57): GPU bez klonu 2,9 s do prvního tokenu, s klonem 11 s; CPU bez klonu 5,4 s, s klonem
 * 3,1 s.
 *
 * Základní konverzace platí pro jeden systémový prompt a jedno vzorkování; jiný ji nahradí. Když
 * klonování selže, systémový prompt jde do každé konverzace zvlášť jako na GPU.
 */
private class LiteRtEngine(private val engine: Engine, private val cloneSystemPrompt: Boolean) : LlmEngine {

    private val lock = Any()

    /** Pod [lock]. */
    private var base: BaseConversation? = null

    /** Pod [lock]. Klonování tady jednou selhalo; dál se nezkouší. */
    private var cloneFailed = false

    private class BaseConversation(val systemPrompt: String, val sampling: LlmSampling, val conversation: Conversation)

    override fun conversation(sampling: LlmSampling): LlmConversation {
        requireNoGrammar(sampling)
        return LiteRtConversation(engine.createConversation(config(sampling, systemPrompt = null, prefill = false)))
    }

    override fun conversation(sampling: LlmSampling, systemPrompt: String?): LlmConversation {
        if (systemPrompt == null) return conversation(sampling)
        requireNoGrammar(sampling)
        if (cloneSystemPrompt) synchronized(lock) {
            if (!cloneFailed) {
                try {
                    val current = base?.takeIf { it.systemPrompt == systemPrompt && it.sampling == sampling }
                        ?: BaseConversation(
                            systemPrompt,
                            sampling,
                            engine.createConversation(config(sampling, systemPrompt, prefill = true)),
                        ).also { created ->
                            closeBase()
                            base = created
                        }
                    return LiteRtConversation(current.conversation.clone())
                } catch (e: Exception) {
                    cloneFailed = true
                    closeBase()
                }
            }
        }
        return LiteRtConversation(engine.createConversation(config(sampling, systemPrompt, prefill = false)))
    }

    /**
     * Gramatiku (`LlmSampling.grammar`) Kotlin API LiteRT-LM 0.19 nemá. Bez ní by odpověď byla volný
     * text, se kterým volající nepočítá, proto selhání místo tichého přechodu.
     */
    private fun requireNoGrammar(sampling: LlmSampling) {
        if (sampling.grammar != null) throw UnsupportedOperationException("LiteRT-LM runtime cannot constrain the reply with a grammar")
    }

    private fun config(sampling: LlmSampling, systemPrompt: String?, prefill: Boolean) = ConversationConfig(
        systemInstruction = systemPrompt?.let { Contents.of(it) },
        samplerConfig = SamplerConfig(topK = sampling.topK, topP = sampling.topP, temperature = sampling.temperature),
        // Preface se renderuje šablonou už při založení; bez tohohle by Qwen3 dostal přemýšlení
        // v preface a bez něj ve zprávě.
        extraContext = NO_THINKING,
        prefillPrefaceOnInit = prefill,
    )

    /** Pod [lock]. */
    private fun closeBase() {
        base?.let { runCatching { it.conversation.close() } }
        base = null
    }

    /** Spočítaná základní konverzace nese systémový prompt; příští se spočítá znovu. */
    override fun forget() {
        synchronized(lock) { closeBase() }
    }

    override fun close() {
        synchronized(lock) { closeBase() }
        engine.close()
    }
}

/** Model s přemýšlením by jinak psal úvahy do zvláštního kanálu a odpověď by přišla mnohem později. */
private val NO_THINKING = mapOf("enable_thinking" to false)

private class LiteRtConversation(private val conversation: Conversation) : LlmConversation {

    override fun send(content: List<LlmContent>, maxOutputTokens: Int?): Flow<String> =
        conversation.sendMessageAsync(
            Contents.of(content.map { it.toLiteRt() }),
            extraContext = NO_THINKING,
            maxOutputToken = maxOutputTokens,
        ).map { it.toString() }

    override fun cancel() = conversation.cancelProcess()

    override fun close() = conversation.close()

    private fun LlmContent.toLiteRt(): Content = when (this) {
        is LlmContent.Text -> Content.Text(text)
        is LlmContent.Audio -> Content.AudioBytes(wav)
        is LlmContent.Image -> Content.ImageBytes(png)
    }
}
