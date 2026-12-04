package eu.tintera.ai.core

import eu.tintera.ai.engine.LlmEngineFactory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Runtime přibalený v aplikaci, nic se nedoinstalovává. Jedna instance na runtime ([factoryClass]).
 *
 * - **Desktop**: aplikace závisí na :ai-litert a :ai-llamacpp-desktop (v Plume :client:desktopApp).
 *   Chybí jen v buildu, který modul nepřibalil — pak se model nenabídne stejně jako bez nativní
 *   knihovny (`DesktopLiteRtPlatform.canRun`).
 * - **Android bez Google Play** (samostatné APK, jiný obchod): aplikace závisí na :ai-litert
 *   a :ai-llamacpp-android přímo. Nativní knihovnu si runtime načte sám jménem
 *   (`System.loadLibrary`), v APK ji systém najde. Runtime, který aplikace nepřibalila, hlásí
 *   [install] jako [RuntimeInstallException] hned, ještě před stažením modelu.
 */
class BundledModelRuntime(
    /** Implementace [LlmEngineFactory], viz konstanty v :ai-engine. */
    private val factoryClass: String,
) : ModelRuntimeLoader {

    private val engines: LlmEngineFactory? by lazy {
        runCatching { loadEngineFactory(BundledModelRuntime::class.java.classLoader, factoryClass) }.getOrNull()
    }

    override fun installed(): Boolean = present

    override fun install(): Flow<ModelDownload> = flow {
        if (!present) throw RuntimeInstallException()
    }

    override fun engines(): LlmEngineFactory = engines ?: throw IllegalStateException("$factoryClass is missing")

    private val present: Boolean by lazy {
        runCatching { Class.forName(factoryClass, false, BundledModelRuntime::class.java.classLoader) }.isSuccess
    }
}
