package eu.tintera.ai.core

import eu.tintera.ai.engine.LlmContent
import eu.tintera.ai.engine.LlmConversation
import eu.tintera.ai.engine.LlmEngine
import eu.tintera.ai.engine.LlmSampling
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

/**
 * Systémový prompt jde přes `generate(variant, prompt, systemPrompt)` a `LlmEngine.conversation(
 * sampling, systemPrompt)`. Kdo ho neumí využít, dostane ho vložený před prompt; LiteRT-LM a
 * routing ho předávají dál.
 */
class SystemPromptTest {

    private class Recorder : OnDeviceAi {
        override suspend fun status(variant: ModelVariant) = OnDeviceAiStatus.Ready
        override suspend fun info(variant: ModelVariant): ModelInfo? = null
        override fun download(variant: ModelVariant, mobileData: Boolean): Flow<ModelDownload> = emptyFlow()
        override suspend fun countTokens(variant: ModelVariant, prompt: String): Int? = null
        override fun generate(variant: ModelVariant, prompt: String): Flow<Generated> = flowOf(Generated(prompt))
    }

    private class SystemAwareRecorder : OnDeviceAi by Recorder() {
        val systemPrompts = mutableListOf<String?>()
        override fun generate(variant: ModelVariant, prompt: String, systemPrompt: String?): Flow<Generated> =
            flowOf(Generated(prompt)).also { systemPrompts += systemPrompt }
    }

    private class RecordingEngine : LlmEngine {
        val sent = mutableListOf<List<LlmContent>>()
        override fun conversation(sampling: LlmSampling): LlmConversation = object : LlmConversation {
            override fun send(content: List<LlmContent>, maxOutputTokens: Int?): Flow<String> = flowOf("ok").also { sent += content }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        override fun close() = Unit
    }

    private val sampling = LlmSampling(topK = 1, topP = 1.0, temperature = 0.0)

    @Test
    fun vychoziGenerateVlozSystemovyPromptPredPrompt() = runTest {
        val ai = Recorder()
        val variant = testModel().variant

        assertEquals(listOf(Generated("Jsi asistent.\n\nAhoj")), ai.generate(variant, "Ahoj", "Jsi asistent.").toList())
        assertEquals(listOf(Generated("Ahoj")), ai.generate(variant, "Ahoj", null).toList())
    }

    @Test
    fun routingPredaSystemovyPromptRuntime() = runTest {
        val liteRt = SystemAwareRecorder()
        val ai = RoutingOnDeviceAi(Recorder(), liteRt)

        ai.generate(testModel().variant, "Ahoj", "Jsi asistent.").toList()

        assertEquals(listOf<String?>("Jsi asistent."), liteRt.systemPrompts)
    }

    @Test
    fun vychoziKonverzaceVlozSystemovyPromptJenDoPrvniZpravy() = runTest {
        val engine = RecordingEngine()
        val conversation = engine.conversation(sampling, "Jsi asistent.")

        conversation.send(listOf(LlmContent.Text("Ahoj"))).toList()
        conversation.send(listOf(LlmContent.Text("Znovu"))).toList()

        assertEquals(listOf("Jsi asistent.\n\nAhoj", "Znovu"), engine.sent.map { (it.single() as LlmContent.Text).text })
    }

    @Test
    fun vychoziKonverzaceBezTextuPridaSystemovyPromptNaZacatek() = runTest {
        val engine = RecordingEngine()

        engine.conversation(sampling, "Přepiš.").send(listOf(LlmContent.Audio(ByteArray(0)))).toList()

        val content = engine.sent.single()
        assertEquals("Přepiš.", (content[0] as LlmContent.Text).text)
        assertIs<LlmContent.Audio>(content[1])
    }

    @Test
    fun konverzaceBezSystemovehoPromptuJeBezeZmeny() = runTest {
        val engine = RecordingEngine()

        engine.conversation(sampling, null).send(listOf(LlmContent.Text("Ahoj"))).toList()

        assertEquals("Ahoj", (engine.sent.single().single() as LlmContent.Text).text)
    }
}
