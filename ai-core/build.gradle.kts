plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

/**
 * Jazykový model v zařízení bez ohledu na aplikaci: rozhraní `OnDeviceAi` a jeho poskytovatelé —
 * Gemini Nano přes ML Kit GenAI (Android), modely z katalogu aplikace stahované na žádost
 * a počítané přes LiteRT-LM nebo llama.cpp (Android, desktop; na iOS zatím llama.cpp), Apple
 * Intelligence přes most do Swiftu (iOS). Stahování modelu, jeho stav pro obrazovku a správa
 * enginu jsou tady.
 *
 * **Nic z aplikace**: prompty, volba modelu pro úlohu, nastavení, texty a UI nese aplikace a co
 * od ní knihovna potřebuje (síť, notifikace stahování, dekódování zvuku, adresář modelů), dostane
 * přes rozhraní. Viz README a docs/cs/ai-v-zarizeni.md, „Modul :client:ai-core“ (z doby v Plume).
 *
 * Runtime modelů (:ai-litert, :ai-llamacpp, :ai-llamacpp-ios) tu není ani při překladu, jen
 * jejich rozhraní (:ai-engine). Odkud se vezme, rozhoduje aplikace (`ModelRuntimeLoader`): přibalený
 * (`BundledModelRuntime` — desktop, Android jako samostatné APK), na Androidu součást z Google
 * Play stahovaná na požádání (`PlayModelRuntime` z volitelného :ai-play-delivery), na iOS
 * slinkovaný frameworkem aplikace. Na Google Play tenhle modul nezávisí.
 */
kotlin {
    jvmToolchain(17)

    compilerOptions {
        optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi")
        // `AtomicReference` ve společném kódu (`ConcurrentMap`).
        optIn.add("kotlin.concurrent.atomics.ExperimentalAtomicApi")
    }

    android {
        namespace = "eu.tintera.ai.core"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        withHostTest {}
        // Keep pravidla pro R8 aplikace, která knihovnu použije (viz soubor).
        optimization {
            consumerKeepRules.apply {
                publish = true
                file("consumer-rules.pro")
            }
        }
    }

    iosArm64()
    iosSimulatorArm64()

    jvm()

    applyDefaultHierarchyTemplate()

    sourceSets {
        // Stahované modely (LiteRT-LM, llama.cpp) jsou ve společném kódu: stahování, stav a engine
        // pro všechny platformy, platforma za `LiteRtPlatform`. Soubory přes kotlinx-io, síť
        // přes `httpDownload` (actual níž).
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kermit)
            implementation(libs.kotlinx.io.core)
            // `ModelRuntimeLoader.engines()` vrací továrnu z ai-engine.
            api(project(":ai-engine"))
        }

        // Co mají Android a desktop společné: HTTP přes `HttpURLConnection`, runtime podle jména
        // třídy (reflexe), `LinkageError` nativní knihovny.
        val javaMain = create("javaMain") {
            dependsOn(commonMain.get())
        }

        androidMain {
            dependsOn(javaMain)
        }

        androidMain.dependencies {
            // Gemini Nano v AICore. Jediné místo v projektu, kde smí být ML Kit GenAI.
            implementation(libs.mlkit.genai.prompt)
            // Popis tvaru pro strukturovaný výstup (`generableStringField`); typy odpovědí
            // a jejich `GenerableProvider` nese aplikace.
            api(libs.mlkit.genai.schema)
            // Stahování modelu na pozadí (`AiModelDownloadWorker`, podtřídu dává aplikace).
            api(libs.androidx.work.runtime)
            implementation(libs.androidx.core.ktx)
            // Žádné Google Play: runtime jako součást z Play je volitelný :ai-play-delivery.
        }

        jvmMain {
            dependsOn(javaMain)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }

        // Úloha stahování (`AiModelDownloadWorker`) běží na opravdovém WorkManageru.
        getByName("androidHostTest").dependencies {
            implementation(libs.androidx.work.testing)
            implementation(libs.robolectric)
        }
    }
}
