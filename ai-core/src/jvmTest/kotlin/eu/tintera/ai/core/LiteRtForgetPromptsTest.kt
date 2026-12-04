package eu.tintera.ai.core

import eu.tintera.ai.engine.LlmContent
import eu.tintera.ai.engine.LlmConversation
import eu.tintera.ai.engine.LlmEngine
import eu.tintera.ai.engine.LlmEngineConfig
import eu.tintera.ai.engine.LlmEngineFactory
import eu.tintera.ai.engine.LlmSampling
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Odhlášení (`forgetPrompts`): uložené systémové prompty všech modelů se smažou, načtený engine
 * zapomene, co drží v paměti, a modely i ostatní keš zůstanou.
 */
class LiteRtForgetPromptsTest {

    private val root = Files.createTempDirectory("ai-forget").toFile()
    private val models = File(root, "ai-models").apply { mkdirs() }
    private val cache = File(root, "ai-cache").apply { mkdirs() }

    private val platform = object : LiteRtPlatform {
        override val modelsDir = models.path
        override val cacheDir = cache.path
        override fun canRun(model: DownloadedModel) = true
        override fun png(path: String, maxSide: Int): ByteArray? = null
        override fun wavClips(path: String): List<ByteArray> = emptyList()
        override fun startDownload(model: DownloadedModel, unmeteredOnly: Boolean, run: suspend () -> Unit) {}
        override fun cancelDownload(model: DownloadedModel) {}
        override suspend fun downloadPending(model: DownloadedModel) = false
    }

    private val gguf = testModel("gguf", ModelRuntime.LlamaCpp)
    private val engines = RecordingEngines()
    private val ai = LiteRtOnDeviceAi(platform, { FakeModelRuntimeLoader(engines = engines) }, AlwaysOnline)

    init {
        File(models, gguf.fileName).writeBytes(TEST_MODEL_BYTES)
    }

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun smazeUlozenePromptyVsechModeluAOstatniNecha() = runBlocking {
        val saved = listOf(
            File(cache, "gguf.gguf_0123456789abcdef.llamastate"),
            File(cache, "gguf.gguf_fedcba9876543210.llamastate.part"),
            // Model, který už katalog aplikace nezná: jeho uložené prompty mohou nést údaje taky.
            File(cache, "stary.gguf_0123456789abcdef.llamastate"),
            File(models, "gguf.gguf_0123456789abcdef.llamastate"),
        )
        val kept = listOf(
            File(cache, "model.litertlm_1793947790_3659530240.xnnpack_cache"),
            File(models, gguf.fileName),
        )
        (saved + kept).forEach { if (!it.exists()) it.writeBytes(byteArrayOf(1)) }

        ai.forgetPrompts()

        saved.forEach { assertFalse(it.exists(), "${it.name} měl být smazaný") }
        kept.forEach { assertTrue(it.exists(), "${it.name} měl zůstat") }
    }

    @Test
    fun nactenyEngineZapomeneAZustaneNacteny() = runBlocking {
        ai.generate(gguf.variant, "Ahoj").toList()

        ai.forgetPrompts()
        ai.generate(gguf.variant, "Znovu").toList()

        assertEquals(1, engines.opened.size, "Engine se nemá kvůli zapomenutí přenačítat")
        assertEquals(1, engines.opened.single().forgets)
    }

    @Test
    fun bezNactenehoEnginuNicNespadne() = runBlocking {
        ai.forgetPrompts()
        assertTrue(engines.opened.isEmpty())
    }

    @Test
    fun routingZapomeneVeVsechRuntime() = runBlocking {
        val nano = CountingAi()
        val apple = CountingAi()
        RoutingOnDeviceAi(geminiNano = nano, liteRt = ai, apple = apple).forgetPrompts()
        assertEquals(1, nano.forgets)
        assertEquals(1, apple.forgets)
    }

    private class CountingAi : OnDeviceAi {
        var forgets = 0
        override suspend fun status(variant: ModelVariant) = OnDeviceAiStatus.Unsupported
        override suspend fun info(variant: ModelVariant): ModelInfo? = null
        override fun download(variant: ModelVariant, mobileData: Boolean): Flow<ModelDownload> = emptyFlow()
        override suspend fun countTokens(variant: ModelVariant, prompt: String): Int? = null
        override fun generate(variant: ModelVariant, prompt: String): Flow<Generated> = emptyFlow()
        override suspend fun forgetPrompts() {
            forgets++
        }
    }

    private class RecordingEngines : LlmEngineFactory {
        val opened = mutableListOf<Engine>()

        override fun open(config: LlmEngineConfig): LlmEngine = Engine().also { opened += it }

        class Engine : LlmEngine {
            var forgets = 0

            override fun conversation(sampling: LlmSampling) = object : LlmConversation {
                override fun send(content: List<LlmContent>, maxOutputTokens: Int?): Flow<String> = flowOf("ok")
                override fun cancel() {}
                override fun close() {}
            }

            override fun forget() {
                forgets++
            }

            override fun close() {}
        }
    }
}
