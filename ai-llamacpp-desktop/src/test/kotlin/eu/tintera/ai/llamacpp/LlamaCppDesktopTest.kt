package eu.tintera.ai.llamacpp

import eu.tintera.ai.engine.LlmBackend
import eu.tintera.ai.engine.LlmContent
import eu.tintera.ai.engine.LlmEngineConfig
import eu.tintera.ai.engine.LlmSampling
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Knihovna z jaru se vybalí, načte a JNI sedí na `LlamaNative` — bez modelu, takže běží
 * při každém `test`. Model se pustí jen s `-PllamaCppTestModel=<soubor.gguf>` (gigabajty).
 *
 * Bez knihovny v jaru (build bez CMake nebo překladače) se testy přeskočí: přeskočil ji už
 * `buildLlamaCppDesktop` a na CI by tam spadl dřív.
 */
class LlamaCppDesktopTest {

    private val cacheDir = createTempDirectory("ai-llamacpp-test").toFile().apply { deleteOnExit() }

    private val bundled = LlamaCppEngineFactory::class.java.getResource("/eu/tintera/ai/llamacpp/native") != null

    /** GPU jen tam, kde ho build má (Metal na Macu s Apple Silicon); jinde ho factory odmítne. */
    private val gpu = System.getProperty("os.name").lowercase().contains("mac") && System.getProperty("os.arch") == "aarch64"

    @Test
    fun missingModelFailsInsteadOfCrashing() {
        if (!bundled) return println("Knihovna llama.cpp v jaru není, test přeskočen.")
        val missing = File(cacheDir, "chybí 😊.gguf").path
        assertFailsWith<IOException> { LlamaCppEngineFactory().open(config(missing)) }
    }

    @Test
    fun modelAnswers() {
        val model = System.getProperty("llamaCppTestModel") ?: return
        check(bundled) { "Knihovna llama.cpp v jaru není" }
        for (backend in listOfNotNull(LlmBackend.Cpu, LlmBackend.Gpu.takeIf { gpu })) {
            val started = System.nanoTime()
            LlamaCppEngineFactory().open(config(model, backend)).use { engine ->
                val loaded = System.nanoTime()
                val pieces = runBlocking {
                    engine.conversation(LlmSampling(topK = 40, topP = 0.95, temperature = 0.7))
                        .send(listOf(LlmContent.Text("Ahoj 😊 Napiš jednou větou česky, co je Praha.")), maxOutputTokens = 64)
                        .toList()
                }
                val answer = pieces.joinToString("")
                val done = System.nanoTime()
                println("$backend: načtení ${(loaded - started) / 1_000_000} ms, odpověď ${(done - loaded) / 1_000_000} ms, ${pieces.size} kusů: $answer")
                assertTrue(answer.isNotBlank())
                // Prompt jde šablonou z GGUF: přemýšlení vypnuté (Qwen3) a konec odpovědi jako token
                // modelu, ne text cizí šablony (Gemma 4 s ChatML končila „<|im_end|>").
                assertFalse("<think>" in answer, "Přemýšlení mělo být vypnuté: $answer")
                assertFalse("<|im_end|>" in answer, "Šablona chatu nesedí: $answer")
            }
        }
    }

    /**
     * Model nechaný otevřený do konce procesu. Bez háku při ukončení JVM by na Macu proces spadl
     * (SIGABRT ve statickém destruktoru Metal backendu) a Gradle by testovací JVM ohlásil jako
     * selhané — kontrolou je tedy samotný konec testu.
     */
    @Test
    fun engineLeftOpenDoesNotCrashAtExit() {
        val model = System.getProperty("llamaCppTestModel") ?: return
        val engine = LlamaCppEngineFactory().open(config(model, if (gpu) LlmBackend.Gpu else LlmBackend.Cpu))
        val pieces = runBlocking {
            engine.conversation(LlmSampling(topK = 40, topP = 0.95, temperature = 0.7))
                .send(listOf(LlmContent.Text("Hi")), maxOutputTokens = 4)
                .toList()
        }
        assertTrue(pieces.isNotEmpty())
        // Záměrně bez engine.close().
    }

    /**
     * Prefix cache (`ael_start` převezme společný začátek s minulým promptem): odpověď nesmí
     * záviset na tom, co se v kontextu počítalo předtím. Greedy (top-k 1), takže stejný prompt
     * dává stejnou odpověď — i po jiném promptu se stejným začátkem a s jinou délkou odpovědi.
     */
    @Test
    fun cachedPrefixGivesTheSameAnswers() {
        val model = System.getProperty("llamaCppTestModel") ?: return
        check(bundled) { "Knihovna llama.cpp v jaru není" }
        val system = "Jsi stručný asistent. Odpovídej česky jedním slovem. ".repeat(20)
        LlamaCppEngineFactory().open(config(model)).use { engine ->
            val greedy = LlmSampling(topK = 1, topP = 1.0, temperature = 0.0)
            fun ask(question: String, tokens: Int): Pair<String, Long> {
                val started = System.nanoTime()
                val answer = runBlocking {
                    engine.conversation(greedy).send(listOf(LlmContent.Text(system + question)), maxOutputTokens = tokens).toList()
                }.joinToString("")
                return answer to (System.nanoTime() - started) / 1_000_000
            }
            val (first, cold) = ask("Jaké je hlavní město Česka?", 8)
            val (other, _) = ask("Jakou barvu má tráva?", 3)
            val (again, warm) = ask("Jaké je hlavní město Česka?", 8)
            println("Prefix cache: první $cold ms, znovu $warm ms; „$first“, „$other“, „$again“")
            assertEquals(first, again)
            assertTrue(other.isNotBlank())
        }
    }

    /**
     * Gramatika (`LlmSampling.grammar`) se systémovým promptem: odpověď je vždycky jedna z povolených
     * a nic za ní, i když by model sám psal větu. Stejná gramatika podruhé (nový sampler v
     * `ael_start`) funguje taky.
     */
    @Test
    fun grammarConstrainsTheAnswer() {
        val model = System.getProperty("llamaCppTestModel") ?: return
        check(bundled) { "Knihovna llama.cpp v jaru není" }
        val labels = listOf("tlak", "teplota", "saturace")
        val grammar = "root ::= \"zadny\" | (\"provest\" | \"zeptat\") \" \" label\nlabel ::= " +
            labels.joinToString(" | ") { "\"$it\"" }
        val allowed = setOf("zadny") + listOf("provest", "zeptat").flatMap { action -> labels.map { "$action $it" } }
        LlamaCppEngineFactory().open(config(model, cpuCores = cpuCores())).use { engine ->
            val sampling = LlmSampling(topK = 40, topP = 0.95, temperature = 0.0, grammar = grammar)
            fun ask(text: String) = runBlocking {
                engine.conversation(sampling, "Urči povel sestry. Odpověz jedním z: $allowed.")
                    .send(listOf(LlmContent.Text(text)), maxOutputTokens = 16)
                    .toList()
            }.joinToString("")
            val answers = listOf("změř tlak", "jaké je dnes počasí", "změř saturaci").map(::ask)
            println("Gramatika: $answers")
            answers.forEach { assertTrue(it in allowed, "Odpověď mimo gramatiku: „$it“") }
        }
    }

    @Test
    fun invalidGrammarFailsBeforeComputing() {
        val model = System.getProperty("llamaCppTestModel") ?: return
        check(bundled) { "Knihovna llama.cpp v jaru není" }
        LlamaCppEngineFactory().open(config(model)).use { engine ->
            val broken = LlmSampling(topK = 1, topP = 1.0, temperature = 0.0, grammar = "root ::= (")
            assertFailsWith<IllegalArgumentException> {
                runBlocking { engine.conversation(broken).send(listOf(LlmContent.Text("Hi")), maxOutputTokens = 4).toList() }
            }
            // Engine zůstal použitelný.
            val answer = runBlocking {
                engine.conversation(LlmSampling(topK = 1, topP = 1.0, temperature = 0.0))
                    .send(listOf(LlmContent.Text("Hi")), maxOutputTokens = 4).toList()
            }
            assertTrue(answer.isNotEmpty())
        }
    }

    /**
     * Jádra (`LlmEngineConfig.cpuCores`): na Linuxu se výpočet připne, jinde se přejdou. Model
     * odpovídá stejně jako bez nich a vlákno volajícího po výpočtu svou masku zase má
     * (připnutí platí jen po dobu výpočtu).
     */
    @Test
    fun pinnedCoresGiveTheSameAnswer() {
        val model = System.getProperty("llamaCppTestModel") ?: return
        check(bundled) { "Knihovna llama.cpp v jaru není" }
        val greedy = LlmSampling(topK = 1, topP = 1.0, temperature = 0.0)
        fun answer(cores: Set<Int>?) = LlamaCppEngineFactory().open(config(model, cpuCores = cores)).use { engine ->
            runBlocking {
                engine.conversation(greedy).send(listOf(LlmContent.Text("Jaké je hlavní město Česka?")), maxOutputTokens = 8).toList()
            }.joinToString("")
        }
        val before = threadAffinity()
        assertEquals(answer(null), answer(cpuCores()))
        assertEquals(before, threadAffinity())
    }

    /**
     * Spočítaný systémový prompt se uloží do `cacheDir` a nově načtený engine ho vezme odtamtud
     * (greedy, takže stejná odpověď). Poškozený soubor se zahodí, prompt se spočítá a uloží znovu.
     */
    @Test
    fun savedSystemPromptIsLoadedInsteadOfComputed() {
        val model = System.getProperty("llamaCppTestModel") ?: return
        check(bundled) { "Knihovna llama.cpp v jaru není" }
        val stateDir = createTempDirectory("ai-llamacpp-state").toFile()
        try {
            val system = "Jsi stručný asistent. Odpovídej česky jedním slovem. ".repeat(20)
            val greedy = LlmSampling(topK = 1, topP = 1.0, temperature = 0.0)
            fun ask(question: String): Pair<String, Long> =
                LlamaCppEngineFactory().open(config(model, cacheDir = stateDir)).use { engine ->
                    val started = System.nanoTime()
                    val answer = runBlocking {
                        engine.conversation(greedy, system).send(listOf(LlmContent.Text(question)), maxOutputTokens = 8).toList()
                    }.joinToString("")
                    answer to (System.nanoTime() - started) / 1_000_000
                }
            fun states() = stateDir.listFiles { file -> file.name.endsWith(".llamastate") }.orEmpty().toList()

            val (computed, computedMs) = ask("Jaké je hlavní město Česka?")
            val state = states().single()
            assertTrue(state.name.startsWith(File(model).name + "_"), state.name)
            val (loaded, loadedMs) = ask("Jaké je hlavní město Česka?")
            val (other, _) = ask("Jakou barvu má tráva?")
            println("Uložený systémový prompt: výpočet $computedMs ms, z disku $loadedMs ms, ${state.length() / 1024} KiB")
            assertEquals(computed, loaded)
            assertTrue(other.isNotBlank())
            assertEquals(listOf(state), states(), "Jiná zpráva uživatele nemá založit další soubor")

            state.writeBytes(ByteArray(100))
            assertEquals(computed, ask("Jaké je hlavní město Česka?").first)
            assertTrue(state.length() > 100, "Poškozený stav se měl uložit znovu")
        } finally {
            stateDir.deleteRecursively()
        }
    }

    /** `forget` vyprázdní paměť kontextu; engine dál odpovídá stejně, jen počítá od začátku. */
    @Test
    fun forgottenEngineAnswersTheSame() {
        val model = System.getProperty("llamaCppTestModel") ?: return
        check(bundled) { "Knihovna llama.cpp v jaru není" }
        val stateDir = createTempDirectory("ai-llamacpp-forget").toFile()
        try {
            LlamaCppEngineFactory().open(config(model, cacheDir = stateDir)).use { engine ->
                val greedy = LlmSampling(topK = 1, topP = 1.0, temperature = 0.0)
                fun ask() = runBlocking {
                    engine.conversation(greedy, "Odpovídej česky jedním slovem.")
                        .send(listOf(LlmContent.Text("Jaké je hlavní město Česka?")), maxOutputTokens = 8).toList()
                }.joinToString("")
                val before = ask()
                engine.forget()
                assertEquals(before, ask())
            }
        } finally {
            stateDir.deleteRecursively()
        }
    }

    /** Polovina jader: na Linuxu se výpočet opravdu připne. */
    private fun cpuCores(): Set<Int> = (0 until (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)).toSet()

    /** `Cpus_allowed_list` aktuálního vlákna na Linuxu, jinde `null`. */
    private fun threadAffinity(): String? = File("/proc/thread-self/status").takeIf { it.canRead() }
        ?.readLines()?.firstOrNull { it.startsWith("Cpus_allowed_list") }

    @Test
    fun gpuWithoutBackendFailsBeforeLoading() {
        if (!bundled) return println("Knihovna llama.cpp v jaru není, test přeskočen.")
        if (gpu) return
        val error = assertFailsWith<IOException> { LlamaCppEngineFactory().open(config(File(cacheDir, "x.gguf").path, LlmBackend.Gpu)) }
        assertTrue("GPU" in error.message.orEmpty())
    }

    private fun config(
        model: String,
        backend: LlmBackend = LlmBackend.Cpu,
        cpuCores: Set<Int>? = null,
        cacheDir: File = this.cacheDir,
    ) = LlmEngineConfig(
        modelPath = model,
        backend = backend,
        audio = false,
        vision = false,
        maxNumTokens = 2_048,
        cacheDir = cacheDir.path,
        cpuCores = cpuCores,
    )
}
