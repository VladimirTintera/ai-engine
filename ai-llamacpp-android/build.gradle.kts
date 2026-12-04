plugins {
    alias(libs.plugins.androidLibrary)
}

/**
 * Nativní knihovna llama.cpp pro Android (`libai_engine_llama.so`); kód nad ní je v :ai-llamacpp.
 *
 * - **llama.cpp je git submodul** (`ai-llamacpp/llama.cpp`, připnutý na vydání `bNNNNN`)
 *   a překládá se z NDK přes CMake (`ai-llamacpp/src/main/cpp`, totéž CMakeLists jako
 *   desktop v :ai-llamacpp-desktop). Žádný hotový wrapper z Maven: ty dělají jednotlivci
 *   a projekt by s nimi měl stejné riziko jako s wrapperem TDLib, jen bez hranice kolem.
 *   Bump = `git -C ai-llamacpp/llama.cpp fetch --depth 1 origin tag bNNNNN` a checkout.
 * - **Samostatný Android modul jen kvůli nativnímu buildu** — KMP plugin pro Android nativní
 *   build z CMake neumí, a kód v Kotlinu sdílí s desktopem.
 * - **Do aplikace ho dává aplikace sama**: přímou závislostí (samostatné APK,
 *   `BundledLiteRtRuntime`), nebo přes součást z Google Play (v Plume :client:llamacppFeature).
 * - **Jen arm64-v8a a x86_64** (x86_64 kvůli emulátoru). Na 32bitových telefonech se model
 *   nenabízí a součást má pro jejich ABI prázdný soubor, viz Plume client/llamacppFeature.
 * - **NDK r28+ kvůli 16KB stránkám**, které Play od Androidu 15 vyžaduje u nativních knihoven.
 */
android {
    namespace = "eu.tintera.ai.llamacpp"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DCMAKE_BUILD_TYPE=Release"
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path("../ai-llamacpp/src/main/cpp/CMakeLists.txt")
            version = libs.versions.cmake.get()
        }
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
    implementation(project(":ai-llamacpp"))
}
