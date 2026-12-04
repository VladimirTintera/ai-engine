plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

/**
 * Modely `.litertlm` přes LiteRT-LM: implementace [eu.tintera.ai.engine.LlmEngineFactory].
 * Jediné místo v projektu, kde smí být `com.google.ai.edge.litertlm`.
 *
 * Na Androidu ho aplikace buď přibalí (samostatné APK, `BundledLiteRtRuntime`), nebo dá do součásti
 * z Google Play stahované až na požádání (:ai-play-delivery, v Plume :client:litertFeature): nativní
 * knihovna má 23 MB a model v zařízení si zapne málokdo.
 * Desktop ho má přímo (v Plume :client:desktopApp). Obě knihovny (`litertlm-android`, `litertlm-jvm`)
 * mají shodné API, kód je proto jen v `commonMain`; knihovnu si bere každá platforma sama —
 * dvě kopie týchž tříd na jedné classpath by se srazily.
 */
kotlin {
    jvmToolchain(17)

    android {
        namespace = "eu.tintera.ai.litert"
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

    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":ai-engine"))
            implementation(libs.kotlinx.coroutines.core)
        }
        androidMain.dependencies {
            implementation(libs.litertlm.android)
            // Gson z LiteRT-LM připnutý pod 2.14 — novější shazuje strukturovaný výstup ML Kitu
            // (viz komentář u verze v libs.versions.toml). Součást z Play se po instalaci načte
            // do TÉHOŽ classloaderu jako ML Kit v základu aplikace, takže připnutí musí být tady.
            implementation(libs.gson)
        }
        jvmMain.dependencies {
            // Jar nese nativní knihovny všech systémů; do balíčku jde jen ta jeho (plugin
            // `plume.litertlm-desktop` v desktopApp Plume).
            implementation(libs.litertlm.jvm)
        }
        getByName("androidHostTest").dependencies {
            implementation(libs.kotlin.test)
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}

// `-PliteRtTestModel=<soubor.litertlm>`: LiteRtSystemPromptTest pustí skutečný model (gigabajty).
// litertlm-jvm je přeložená pro Javu 21 (class file 65), kód modulu zůstává na 17 kvůli Androidu.
tasks.named<Test>("jvmTest") {
    providers.gradleProperty("liteRtTestModel").orNull?.let { systemProperty("liteRtTestModel", it) }
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
