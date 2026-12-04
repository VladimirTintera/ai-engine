plugins {
    alias(libs.plugins.androidLibrary)
}

/**
 * Runtime modelu jako součást z Google Play stahovaná až na požádání (Play Feature Delivery):
 * `PlayModelRuntime` a `SplitInstallConfirmations`. Jediné místo v projektu s
 * `com.google.android.play`.
 *
 * **Volitelný.** :ai-core o Play nic neví; runtime mu dává aplikace přes `ModelRuntimeLoader`.
 * - Aplikace z Google Play, která chce runtime mimo základ: závisí na tomhle modulu, deklaruje
 *   dynamic-feature moduly (bez kódu, jen závislost na :ai-litert / :ai-llamacpp-android)
 *   a předá `PlayModelRuntime`.
 * - Aplikace jako samostatné APK (jiný obchod, přímá instalace): tenhle modul NEPOUŽIJE, runtime
 *   dá do aplikace přímo (:ai-litert, :ai-llamacpp-android) a předá `BundledModelRuntime`
 *   z :ai-core. Mimo Play by doinstalace stejně selhala (`APP_NOT_OWNED`, -15).
 *
 * Jen Android, proto obyčejná Android knihovna, ne KMP.
 */
android {
    namespace = "eu.tintera.ai.play"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Kotlin/Android je v AGP 9 vestavěný — plugin org.jetbrains.kotlin.android se neaplikuje.
kotlin {
    jvmToolchain(17)
}

dependencies {
    // `PlayModelRuntime` je `ModelRuntimeLoader` z :ai-core.
    api(project(":ai-core"))
    // `api`, protože žádost o souhlas (`SplitInstallConfirmations.Request`) nese stav instalace.
    api(libs.play.feature.delivery)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kermit)
}
