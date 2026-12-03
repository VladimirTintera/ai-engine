// JNI most mezi `LlamaNative` (Kotlin, :ai-llamacpp) a jádrem nad llama.cpp (`ai_engine_llama.h`).
// Android a desktop; iOS volá jádro přímo přes cinterop.
//
// Text jde přes hranici jako BAJTY UTF-8, ne jako `jstring`: JNI `NewStringUTF`
// a `GetStringUTFChars` pracují s „modified UTF-8", ve kterém emoji (čtyřbajtové znaky)
// vypadají jinak, a CheckJNI na ně aplikaci shodí. Konverzace bývají emoji plné. Totéž platí
// pro cestu k modelu: na Windows ji ggml otevírá jako UTF-8 (`ggml_fopen`) a jméno uživatele
// v `%LOCALAPPDATA%` bývá s diakritikou.

#include <jni.h>

#include <string>
#include <vector>

#include "ai_engine_llama.h"

namespace {

std::string bytes(JNIEnv *env, jbyteArray array) {
    const jsize length = env->GetArrayLength(array);
    std::string out(static_cast<size_t>(length), '\0');
    env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte *>(out.data()));
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_eu_tintera_ai_llamacpp_LlamaNative_init(JNIEnv *, jclass) {
    ael_init();
}

/** Má build GPU backend (Metal na Macu) a našel zařízení? Volá se po `init`, nic nenačítá. */
JNIEXPORT jboolean JNICALL
Java_eu_tintera_ai_llamacpp_LlamaNative_hasGpu(JNIEnv *, jclass) {
    return ael_has_gpu() ? JNI_TRUE : JNI_FALSE;
}

/** [jcpus] = jádra pro výpočet, `null` = kdekoli; [jstateDir] = adresář stavu v UTF-8, `null` = neukládat. */
JNIEXPORT jlong JNICALL
Java_eu_tintera_ai_llamacpp_LlamaNative_load(JNIEnv *env, jclass, jbyteArray jpath, jint nCtx, jint nThreads,
                                             jint nThreadsBatch, jboolean gpu, jintArray jcpus, jbyteArray jstateDir) {
    const std::string path = bytes(env, jpath);
    const std::string stateDir = jstateDir != nullptr ? bytes(env, jstateDir) : std::string();
    std::vector<int32_t> cpus;
    if (jcpus != nullptr) {
        cpus.resize(static_cast<size_t>(env->GetArrayLength(jcpus)));
        env->GetIntArrayRegion(jcpus, 0, static_cast<jsize>(cpus.size()), reinterpret_cast<jint *>(cpus.data()));
    }
    return reinterpret_cast<jlong>(ael_load(path.c_str(), nCtx, nThreads, nThreadsBatch, gpu == JNI_TRUE,
                                            cpus.empty() ? nullptr : cpus.data(), static_cast<int32_t>(cpus.size()),
                                            jstateDir != nullptr ? stateDir.c_str() : nullptr));
}

/**
 * Viz `ael_start`: 0 = v pořádku, záporné číslo = chyba. [jsystem] = systémový prompt v UTF-8,
 * [jgrammar] = GBNF v UTF-8; `null` = bez nich.
 */
JNIEXPORT jint JNICALL
Java_eu_tintera_ai_llamacpp_LlamaNative_start(JNIEnv *env, jclass, jlong handle, jbyteArray jsystem,
                                                     jbyteArray jprompt, jint topK, jfloat topP, jfloat temperature,
                                                     jint maxTokens, jbyteArray jgrammar) {
    const std::string system = jsystem != nullptr ? bytes(env, jsystem) : std::string();
    const std::string prompt = bytes(env, jprompt);
    const std::string grammar = jgrammar != nullptr ? bytes(env, jgrammar) : std::string();
    return ael_start(reinterpret_cast<ael_session *>(handle), jsystem != nullptr ? system.data() : nullptr,
                     system.size(), prompt.data(), prompt.size(), topK, topP, temperature, maxTokens,
                     jgrammar != nullptr ? grammar.c_str() : nullptr);
}

/**
 * Další kus odpovědi jako bajty UTF-8; prázdné pole, když token ještě nedotvořil znak, `null`
 * na konci (konec věty modelu, strop tokenů, plný kontext nebo chyba).
 */
JNIEXPORT jbyteArray JNICALL
Java_eu_tintera_ai_llamacpp_LlamaNative_next(JNIEnv *env, jclass, jlong handle) {
    const char *out = nullptr;
    const int32_t length = ael_next(reinterpret_cast<ael_session *>(handle), &out);
    if (length < 0) return nullptr;
    jbyteArray array = env->NewByteArray(length);
    if (length > 0) env->SetByteArrayRegion(array, 0, length, reinterpret_cast<const jbyte *>(out));
    return array;
}

JNIEXPORT void JNICALL
Java_eu_tintera_ai_llamacpp_LlamaNative_forget(JNIEnv *, jclass, jlong handle) {
    ael_forget(reinterpret_cast<ael_session *>(handle));
}

JNIEXPORT void JNICALL
Java_eu_tintera_ai_llamacpp_LlamaNative_free(JNIEnv *, jclass, jlong handle) {
    ael_free(reinterpret_cast<ael_session *>(handle));
}

}  // extern "C"
