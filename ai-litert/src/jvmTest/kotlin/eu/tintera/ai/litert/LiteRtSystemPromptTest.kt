package eu.tintera.ai.litert

import eu.tintera.ai.engine.LlmBackend
import eu.tintera.ai.engine.LlmContent
import eu.tintera.ai.engine.LlmEngineConfig
import eu.tintera.ai.engine.LlmSampling
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Systémový prompt přes klon spočítané konverzace (`LiteRtEngine.conversation(sampling,
 * systemPrompt)`) se skutečným modelem. Gigabajty, proto jen s
 * `-PliteRtTestModel=<soubor.litertlm>`; bez něj se test přeskočí.
 */
class LiteRtSystemPromptTest {

    @Test
    fun clonedSystemPromptGivesTheSameAnswersFaster() {
        val model = System.getProperty("liteRtTestModel") ?: return
        val cacheDir = createTempDirectory("ai-litert-test").toFile().apply { deleteOnExit() }
        val engine = LiteRtEngineFactory().open(
            LlmEngineConfig(model, LlmBackend.Cpu, audio = false, vision = false, maxNumTokens = 2_048, cacheDir = cacheDir.path),
        )
        engine.use {
            val greedy = LlmSampling(topK = 1, topP = 1.0, temperature = 0.0)
            val system = "You pick one action for a voice command in a nursing app. Actions: start blood pressure, " +
                "start temperature, louder, quieter, network status, nothing. Answer with the action name only. ".repeat(8)
            fun ask(question: String): Pair<String, Long> {
                val started = System.nanoTime()
                val answer = runBlocking {
                    engine.conversation(greedy, system).use { conversation ->
                        conversation.send(listOf(LlmContent.Text(question)), maxOutputTokens = 8).toList().joinToString("")
                    }
                }
                return answer to (System.nanoTime() - started) / 1_000_000
            }
            val (first, cold) = ask("Transcript: please measure the blood pressure")
            val (other, warm1) = ask("Transcript: make it louder")
            val (again, warm2) = ask("Transcript: please measure the blood pressure")
            println("System prompt clone: first $cold ms (with prefill), then $warm1 ms and $warm2 ms; „$first“, „$other“, „$again“")
            assertEquals(first, again)
            assertTrue(other.isNotBlank())
            assertTrue(warm2 < cold, "A cloned conversation should not compute the system prompt again ($warm2 ms vs $cold ms)")
        }
    }
}
