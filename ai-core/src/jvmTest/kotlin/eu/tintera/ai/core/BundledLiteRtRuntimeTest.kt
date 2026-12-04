package eu.tintera.ai.core

import eu.tintera.ai.engine.LlmEngine
import eu.tintera.ai.engine.LlmEngineConfig
import eu.tintera.ai.engine.LlmEngineFactory
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

/**
 * Přibalený runtime ([BundledLiteRtRuntime]): desktop a Android bez Google Play. Továrnu najde
 * podle jména na classpath; když ji aplikace nepřibalila, instalace selže hned.
 */
class BundledLiteRtRuntimeTest {

    @Test
    fun bundledFactoryIsInstalledAndLoads() = runTest {
        val runtime = BundledLiteRtRuntime(BundledFactory::class.java.name)

        assertTrue(runtime.installed())
        assertTrue(runtime.install().toList().isEmpty())
        assertIs<BundledFactory>(runtime.engines())
    }

    @Test
    fun missingFactoryFailsInstall() = runTest {
        val runtime = BundledLiteRtRuntime("eu.tintera.ai.missing.EngineFactory")

        assertFalse(runtime.installed())
        assertFailsWith<RuntimeInstallException> { runtime.install().toList() }
        assertFailsWith<IllegalStateException> { runtime.engines() }
    }
}

/** Továrna, kterou [BundledLiteRtRuntime] vytvoří reflexí; model nenačítá. */
class BundledFactory : LlmEngineFactory {
    override fun open(config: LlmEngineConfig): LlmEngine = error("not used")
}
