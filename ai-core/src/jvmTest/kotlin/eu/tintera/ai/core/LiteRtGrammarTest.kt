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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Gramatika (`generate` s `grammar`) jde jen do llama.cpp, a to s teplotou 0; jinde selže dřív,
 * než se načte model. Jádra (`cpuCores`) jdou z aplikace do konfigurace enginu.
 */
class LiteRtGrammarTest {

    private val root = Files.createTempDirectory("ai-grammar").toFile()
    private val models = File(root, "ai-models").apply { mkdirs() }

    private val platform = object : LiteRtPlatform {
        override val modelsDir = models.path
        override val cacheDir = File(root, "ai-cache").path
        override fun canRun(model: DownloadedModel) = true
        override fun png(path: String, maxSide: Int): ByteArray? = null
        override fun wavClips(path: String): List<ByteArray> = emptyList()
        override fun startDownload(model: DownloadedModel, unmeteredOnly: Boolean, run: suspend () -> Unit) {}
        override fun cancelDownload(model: DownloadedModel) {}
        override suspend fun downloadPending(model: DownloadedModel) = false
    }

    private val litert = testModel("litert")
    private val gguf = testModel("gguf", ModelRuntime.LlamaCpp)

    private val engines = RecordingEngines()
    private val ai = LiteRtOnDeviceAi(
        platform, { FakeModelRuntimeLoader(engines = engines) }, AlwaysOnline,
        cpuCores = { model -> if (model == gguf) setOf(0, 1, 2) else null },
    )

    init {
        listOf(litert, gguf).forEach { File(models, it.fileName).writeBytes(TEST_MODEL_BYTES) }
    }

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun gramatikaJdeDoLlamySteplotouNula() = runBlocking {
        val result = ai.generate(gguf.variant, "změř tlak", "Jsi asistent.", GRAMMAR).last()

        assertEquals("provest tlak", result.text)
        val sampling = engines.samplings.single()
        assertEquals(GRAMMAR, sampling.grammar)
        assertEquals(0.0, sampling.temperature)
    }

    @Test
    fun bezGramatikyZustavaBezneVzorkovani() = runBlocking {
        ai.generate(gguf.variant, "Ahoj", "Jsi asistent.", grammar = null).toList()
        ai.generate(gguf.variant, "Ahoj").toList()

        engines.samplings.forEach { assertNull(it.grammar) }
        assertTrue(engines.samplings.all { it.temperature > 0.0 })
    }

    @Test
    fun liteRtGramatikuOdmitneDrivNezNacteModel() = runBlocking {
        assertFalse(ai.supportsGrammar(litert.variant))
        assertTrue(ai.supportsGrammar(gguf.variant))

        // Ne OnDeviceAiException(ModelError): model je v pořádku, volající chce, co runtime neumí.
        assertFailsWith<UnsupportedOperationException> { ai.generate(litert.variant, "změř tlak", null, GRAMMAR).toList() }
        assertTrue(engines.configs.isEmpty())
    }

    @Test
    fun vychoziOnDeviceAiGramatikuOdmitne() = runBlocking {
        val plain = object : OnDeviceAi {
            override suspend fun status(variant: ModelVariant) = OnDeviceAiStatus.Ready
            override suspend fun info(variant: ModelVariant): ModelInfo? = null
            override fun download(variant: ModelVariant, mobileData: Boolean): Flow<ModelDownload> = flowOf()
            override suspend fun countTokens(variant: ModelVariant, prompt: String): Int? = null
            override fun generate(variant: ModelVariant, prompt: String): Flow<Generated> = flowOf(Generated(prompt))
        }

        assertFalse(plain.supportsGrammar(gguf.variant))
        assertFailsWith<UnsupportedOperationException> { plain.generate(gguf.variant, "x", null, GRAMMAR).toList() }
        assertEquals("x", plain.generate(gguf.variant, "x", null, grammar = null).last().text)
    }

    @Test
    fun routingPredaGramatikuStazenemuModelu() = runBlocking {
        val routing = RoutingOnDeviceAi(geminiNano = NoopOnDeviceAi, liteRt = ai)

        assertTrue(routing.supportsGrammar(gguf.variant))
        assertEquals("provest tlak", routing.generate(gguf.variant, "změř tlak", null, GRAMMAR).last().text)
        assertEquals(GRAMMAR, engines.samplings.single().grammar)
    }

    @Test
    fun jadraJdouDoKonfiguraceEnginu() = runBlocking {
        ai.generate(gguf.variant, "Ahoj").toList()
        ai.generate(litert.variant, "Ahoj").toList()

        assertEquals(listOf(setOf(0, 1, 2), null), engines.configs.map { it.cpuCores })
    }

    private class RecordingEngines : LlmEngineFactory {
        val configs = mutableListOf<LlmEngineConfig>()
        val samplings = mutableListOf<LlmSampling>()

        override fun open(config: LlmEngineConfig): LlmEngine {
            configs += config
            return object : LlmEngine {
                override fun conversation(sampling: LlmSampling) = object : LlmConversation {
                    override fun send(content: List<LlmContent>, maxOutputTokens: Int?): Flow<String> =
                        flowOf("provest", " tlak").also { samplings += sampling }
                    override fun cancel() {}
                    override fun close() {}
                }

                override fun close() {}
            }
        }
    }

    private companion object {
        const val GRAMMAR = "root ::= \"zadny\" | \"provest tlak\""
    }
}
