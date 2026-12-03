// Jádro mostu k llama.cpp (C API v `ai_engine_llama.h`): načtení modelu, šablona promptu,
// generování po tokenech. Model počítá stabilní C API z `llama.h`; celou knihovnu `common`
// z příkladů nebereme — mění se s každým vydáním a táhne si vlastní závislosti (stahování, HTTP).
//
// Z `common` jde jen engine Jinja (`common/jinja`, s `json` a `unicode`), kterým se prompt
// skládá šablonou z GGUF. Vestavěné šablony `llama_chat_apply_template` neznají novější modely
// (Gemma 4 by dostala ChatML a odpovídala s `<|im_end|>`) a neumí vypnout přemýšlení
// (`enable_thinking` u Qwen3). Vestavěná šablona zůstává jako záloha, když Jinja selže.
//
// Volá ho JNI most (`ai_engine_llama_jni.cpp`, Android a desktop) i Kotlin/Native na iOS
// (:ai-llamacpp-ios, cinterop). Liší se jen logování.

// `sched_setaffinity` a `cpu_set_t` jsou v glibc i bionic jen s _GNU_SOURCE; musí být před hlavičkami.
#if defined(__linux__) && !defined(_GNU_SOURCE)
#define _GNU_SOURCE
#endif

#include "ai_engine_llama.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <exception>
#include <filesystem>
#include <memory>
#include <string>
#include <vector>

#include "jinja/caps.h"
#include "jinja/lexer.h"
#include "jinja/parser.h"
#include "jinja/runtime.h"
#include "jinja/value.h"
#include "json.h"
#include "llama.h"

#if defined(__linux__)
#include <sched.h>

#include <cerrno>
#include <cstring>
#endif

#define LOG_TAG "AiEngineLlama"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#else
// Desktop a iOS: na standardní chybový výstup, který ladicí běh (Xcode) ukáže v konzoli.
#include <cstdio>
#define LOGW(...) (std::fprintf(stderr, LOG_TAG " W: " __VA_ARGS__), std::fputc('\n', stderr))
#define LOGE(...) (std::fprintf(stderr, LOG_TAG " E: " __VA_ARGS__), std::fputc('\n', stderr))
#endif

namespace {

/** Šablona chatu z GGUF (Jinja), přeložená jednou při načtení modelu. */
struct ChatTemplate {
    /** Zdroj, jak ho vrátil lexer; pro hlášky chyb za běhu šablony. */
    std::string source;
    jinja::program program;
    /** Šablona bere obsah zprávy jen jako seznam částí (`[{type: text, text: …}]`), ne řetězec. */
    bool typedContent = false;
};

}  // namespace

struct ael_session {
    llama_model *model = nullptr;
    /** `nullptr`, když model šablonu nemá nebo ji engine Jinja nepřečetl. */
    std::unique_ptr<ChatTemplate> chatTemplate;
    llama_context *ctx = nullptr;
    /** Řetěz samplerů bez gramatiky (top-k, top-p, teplota, výběr). */
    llama_sampler *sampler = nullptr;
    /** Gramatika odpovědi, `nullptr` = volný text; mimo řetěz, viz `sampleToken`. */
    llama_sampler *grammar = nullptr;
    /** Kandidáti přes celý slovník pro výběr tokenu s gramatikou; buffer se nepřiděluje znovu. */
    std::vector<llama_token_data> candidates;
#if defined(__linux__)
    /** Jádra, na kterých smí výpočet běžet; platí jen s [pinned]. */
    cpu_set_t cpus{};
    bool pinned = false;
    /** Systém masku jednou odmítl; dál se nezkouší a nehlásí. */
    bool pinFailed = false;
#endif
    /**
     * Tokeny, které jsou teď v paměti kontextu (prompt i vygenerované), v pořadí pozic. Další
     * `ael_start` z nich převezme společný začátek a spočítá jen zbytek (prefix cache).
     */
    std::vector<llama_token> cached;
    /** Kam se ukládá spočítaný systémový prompt; prázdný = neukládá se (viz `saveState`). */
    std::string stateDir;
    /** Začátek jmen souborů stavu: jméno souboru modelu, aby se smazaly s ním. */
    std::string stateName;
    /** Otisk souboru modelu (velikost, čas změny, velikost kontextu); jiný model = jiný soubor stavu. */
    uint64_t modelStamp = 0;
    /** Systémový prompt, pro který platí [boundary] (viz `systemBoundary`). */
    std::string boundarySystem;
    size_t boundary = 0;
    int32_t generated = 0;
    int32_t maxTokens = 0;
    bool finished = true;
    /** Bajty posledního tokenu, které ještě netvoří celý znak UTF-8. */
    std::string pending;
    /** Kus vydaný posledním `ael_next`; ukazatel na něj platí do dalšího volání. */
    std::string out;
};

namespace {

constexpr int32_t kBatchSize = 512;

void logCallback(ggml_log_level level, const char *text, void *) {
#ifdef __ANDROID__
    if (level == GGML_LOG_LEVEL_ERROR) {
        __android_log_write(ANDROID_LOG_ERROR, LOG_TAG, text);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        __android_log_write(ANDROID_LOG_WARN, LOG_TAG, text);
    }
#else
    // Text od llama.cpp končí koncem řádku sám.
    if (level == GGML_LOG_LEVEL_ERROR || level == GGML_LOG_LEVEL_WARN) std::fputs(text, stderr);
#endif
}

/**
 * Po dobu svého života drží vlákno volajícího na jádrech ze `session->cpus` a pak mu vrátí
 * původní masku. To stačí na celý výpočet: ggml (bez OpenMP a bez připojeného poolu vláken) si
 * pracovní vlákna zakládá při každém výpočtu grafu znovu a nové vlákno masku zdědí od toho, kdo
 * ho založil. Pool s vlastní maskou (`ggml_threadpool_new`) by naopak natrvalo připnul vlákno,
 * které ho založí nebo probudí — tady vlákno z poolu korutin, na kterém běží i jiná práce aplikace.
 */
class PinnedThread {
public:
    explicit PinnedThread(ael_session *session) {
#if defined(__linux__)
        if (!session->pinned || session->pinFailed) return;
        if (sched_getaffinity(0, sizeof(previous_), &previous_) != 0) return;
        if (sched_setaffinity(0, sizeof(session->cpus), &session->cpus) != 0) {
            LOGW("CPU affinity rejected (%s), computing without it", std::strerror(errno));
            session->pinFailed = true;
            return;
        }
        restore_ = true;
#else
        (void) session;
#endif
    }

    ~PinnedThread() {
#if defined(__linux__)
        if (restore_) sched_setaffinity(0, sizeof(previous_), &previous_);
#endif
    }

    PinnedThread(const PinnedThread &) = delete;
    PinnedThread &operator=(const PinnedThread &) = delete;

private:
#if defined(__linux__)
    cpu_set_t previous_{};
    bool restore_ = false;
#endif
};

/** Délka nejdelšího začátku [text], který končí celým znakem UTF-8. */
size_t completeUtf8Prefix(const std::string &text) {
    size_t i = text.size();
    // Nejvýš tři bajty zpátky může začínat neúplný znak.
    for (size_t back = 1; back <= 3 && back <= text.size(); back++) {
        const auto c = static_cast<unsigned char>(text[text.size() - back]);
        if ((c & 0xC0) == 0x80) continue; // pokračovací bajt
        size_t needed = 1;
        if ((c & 0xE0) == 0xC0) needed = 2;
        else if ((c & 0xF0) == 0xE0) needed = 3;
        else if ((c & 0xF8) == 0xF0) needed = 4;
        if (needed > back) i = text.size() - back;
        break;
    }
    return i;
}

std::string tokenText(const llama_vocab *vocab, llama_token token) {
    if (token == LLAMA_TOKEN_NULL) return {};
    const char *text = llama_vocab_get_text(vocab, token);
    return text != nullptr ? text : "";
}

/** Přeloží šablonu z GGUF; `nullptr`, když žádná není nebo jí engine Jinja nerozumí. */
std::unique_ptr<ChatTemplate> parseTemplate(const char *source) {
    if (source == nullptr || *source == '\0') return nullptr;
    try {
        auto tmpl = std::make_unique<ChatTemplate>();
        jinja::lexer lexer;
        const auto tokens = lexer.tokenize(source);
        tmpl->program = jinja::parse_from_tokens(tokens);
        tmpl->source = tokens.source;
        const jinja::caps caps = jinja::caps_get(tmpl->program);
        tmpl->typedContent = !caps.supports_string_content && caps.supports_typed_content;
        return tmpl;
    } catch (const std::exception &e) {
        LOGW("Chat template could not be parsed (%s), using the built-in one", e.what());
        return nullptr;
    }
}

/**
 * Systémový prompt [system] (prázdný = žádný) a zpráva uživatele [prompt] ve šabloně modelu,
 * s výzvou k odpovědi a vypnutým přemýšlením (`enable_thinking=false`, jak slibuje
 * `LlmConversation`). `false`, když šablona za běhu selhala.
 */
bool renderTemplate(const ChatTemplate &tmpl, const llama_vocab *vocab, const std::string &system,
                    const std::string &prompt, std::string &out) {
    try {
        const auto content = [&](const std::string &text) {
            return tmpl.typedContent ? common_json::array({common_json{{"type", "text"}, {"text", text}}}) : common_json(text);
        };
        common_json messages = common_json::array();
        if (!system.empty()) messages.push_back(common_json{{"role", "system"}, {"content", content(system)}});
        messages.push_back(common_json{{"role", "user"}, {"content", content(prompt)}});
        const common_json inputs{
            {"messages", messages},
            {"add_generation_prompt", true},
            {"enable_thinking", false},
        };
        jinja::context ctx(tmpl.source);
        jinja::global_from_json(ctx, inputs, false);
        ctx.set_val("bos_token", jinja::mk_val<jinja::value_string>(tokenText(vocab, llama_vocab_bos(vocab))));
        ctx.set_val("eos_token", jinja::mk_val<jinja::value_string>(tokenText(vocab, llama_vocab_eos(vocab))));
        jinja::runtime runtime(ctx);
        out = jinja::runtime::gather_string_parts(runtime.execute(tmpl.program))->as_string().str();
    } catch (const std::exception &e) {
        LOGW("Chat template failed (%s)", e.what());
        return false;
    }
    // Šablona obvykle začíná `bos_token` a `llama_tokenize` ho přidá znovu — model by dostal dva.
    const std::string bos = tokenText(vocab, llama_vocab_bos(vocab));
    if (!bos.empty() && llama_vocab_get_add_bos(vocab) && out.compare(0, bos.size(), bos) == 0) {
        out.erase(0, bos.size());
    }
    return true;
}

/**
 * Prompt v šabloně modelu: šablonou z GGUF přes Jinja, a když to nejde, vestavěnou šablonou
 * llama.cpp; neznámou vestavěnou nahradí ChatML, které používá většina modelů.
 *
 * Systémový prompt jde jako systémový tah, ne jako text na začátku zprávy uživatele: Gemma 4 E2B
 * s pokynem ve zprávě spouštěla povel u 22 % vět, které povel nebyly, se systémovým tahem u 0,4 %.
 * Šablona, která systémovou roli nezná (vyhodí výjimku), ho dostane na začátku zprávy uživatele.
 */
std::string applyTemplate(const ael_session *session, const std::string &system, const std::string &prompt) {
    const llama_model *model = session->model;
    if (session->chatTemplate != nullptr) {
        std::string rendered;
        const llama_vocab *vocab = llama_model_get_vocab(model);
        if (renderTemplate(*session->chatTemplate, vocab, system, prompt, rendered)) return rendered;
        if (!system.empty() && renderTemplate(*session->chatTemplate, vocab, {}, system + "\n\n" + prompt, rendered)) {
            LOGW("Chat template without the system role, system prompt goes into the user message");
            return rendered;
        }
        LOGW("Chat template failed, using the built-in one");
    }
    std::vector<llama_chat_message> messages;
    if (!system.empty()) messages.push_back({"system", system.c_str()});
    messages.push_back({"user", prompt.c_str()});
    const char *tmpl = llama_model_chat_template(model, nullptr);
    std::vector<char> buffer((system.size() + prompt.size()) * 2 + 512);
    for (const char *candidate : {tmpl, "chatml"}) {
        if (candidate == nullptr) continue;
        int32_t length = llama_chat_apply_template(candidate, messages.data(), messages.size(), true, buffer.data(),
                                                   static_cast<int32_t>(buffer.size()));
        if (length > static_cast<int32_t>(buffer.size())) {
            buffer.resize(static_cast<size_t>(length));
            length = llama_chat_apply_template(candidate, messages.data(), messages.size(), true, buffer.data(), length);
        }
        if (length >= 0) return {buffer.data(), static_cast<size_t>(length)};
        LOGW("Chat template not supported, trying ChatML");
    }
    return system.empty() ? prompt : system + "\n\n" + prompt;
}

/**
 * Kolik tokenů z paměti kontextu jde převzít pro [tokens]: společný začátek s tím, co v ní je,
 * a z paměti smaže zbytek. Aspoň jeden token se vždycky spočítá znovu — jinak by nebyly logity
 * pro první token odpovědi. 0 = paměť je prázdná a počítá se celý prompt.
 *
 * Paměť, která konec smazat neumí (rekurentní vrstvy, např. Qwen3.5), nebo posuvné okno (SWA,
 * Gemma), které už zapomnělo pozice potřebné pro pokračování, se smaže celá. Stejnou kontrolu
 * dělá `llama-server` (`llama_memory_seq_pos_min` proti `n_swa`).
 */
size_t reuseCachedPrefix(ael_session *session, const std::vector<llama_token> &tokens) {
    llama_memory_t memory = llama_get_memory(session->ctx);
    const auto &cached = session->cached;
    size_t keep = 0;
    while (keep < cached.size() && keep < tokens.size() && cached[keep] == tokens[keep]) keep++;
    if (keep >= tokens.size()) keep = tokens.empty() ? 0 : tokens.size() - 1;

    if (keep > 0 && llama_memory_seq_rm(memory, 0, static_cast<llama_pos>(keep), -1)) {
        const llama_pos posMin = llama_memory_seq_pos_min(memory, 0);
        const int32_t swa = std::max(1, llama_model_n_swa(session->model));
        const llama_pos needed = std::max(0, static_cast<int32_t>(keep) - swa);
        if (posMin >= 0 && posMin <= needed) {
            session->cached.resize(keep);
            return keep;
        }
    }
    llama_memory_clear(memory, true);
    session->cached.clear();
    return 0;
}

constexpr const char *kStateSuffix = ".llamastate";

/** Kolik souborů stavu si drží jeden model; starší se mažou. Každý má desítky MB. */
constexpr size_t kMaxSavedStates = 4;

std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text) {
    const int32_t needed = -llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()), nullptr, 0, true, true);
    std::vector<llama_token> tokens(static_cast<size_t>(std::max(needed, 0)));
    if (llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()), tokens.data(),
                       static_cast<int32_t>(tokens.size()), true, true) < 0) {
        tokens.clear();
    }
    return tokens;
}

/** FNV-1a: stabilní mezi spuštěními a platformami (`std::hash` není). */
uint64_t fnv1a(const std::string &data, uint64_t hash = 14695981039346656037ULL) {
    for (const char c : data) {
        hash ^= static_cast<unsigned char>(c);
        hash *= 1099511628211ULL;
    }
    return hash;
}

size_t commonPrefix(const std::vector<llama_token> &a, const std::vector<llama_token> &b) {
    size_t n = 0;
    while (n < a.size() && n < b.size() && a[n] == b[n]) n++;
    return n;
}

/**
 * Kolik prvních tokenů promptu patří systémovému promptu [system]: společný začátek dvou promptů
 * s ním a s různou zprávou uživatele. Hranice šablony (`<|turn>user`) se tak nemusí znát a do
 * uloženého stavu se nikdy nedostane nic ze zprávy uživatele.
 */
size_t systemBoundary(ael_session *session, const std::string &system) {
    if (session->boundary > 0 && session->boundarySystem == system) return session->boundary;
    const llama_vocab *vocab = llama_model_get_vocab(session->model);
    const size_t boundary = commonPrefix(tokenize(vocab, applyTemplate(session, system, "a")),
                                         tokenize(vocab, applyTemplate(session, system, "Z")));
    session->boundarySystem = system;
    session->boundary = boundary;
    return boundary;
}

std::filesystem::path statePath(const ael_session *session, const std::string &system) {
    char hash[24];
    std::snprintf(hash, sizeof(hash), "_%016llx", static_cast<unsigned long long>(fnv1a(system, session->modelStamp)));
    return std::filesystem::u8path(session->stateDir) / std::filesystem::u8path(session->stateName + hash + kStateSuffix);
}

/**
 * Načte uložený systémový prompt z [path] do paměti kontextu místo toho, co v ní je. `false`,
 * když soubor není nebo nejde přečíst (jiná verze llama.cpp, poškozený); nečitelný se smaže,
 * příští výpočet ho uloží znovu.
 */
bool restoreState(ael_session *session, const std::filesystem::path &path) {
    std::error_code error;
    if (!std::filesystem::exists(path, error)) return false;
    llama_memory_t memory = llama_get_memory(session->ctx);
    llama_memory_clear(memory, true);
    session->cached.assign(llama_n_ctx(session->ctx), 0);
    size_t count = 0;
    const size_t read = llama_state_seq_load_file(session->ctx, path.u8string().c_str(), 0, session->cached.data(),
                                                  session->cached.size(), &count);
    if (read == 0 || count == 0) {
        LOGW("Saved system prompt state could not be read, computing it again");
        llama_memory_clear(memory, true);
        session->cached.clear();
        std::filesystem::remove(path, error);
        return false;
    }
    session->cached.resize(count);
    // Naposledy použitý přežije úklid (`pruneStates`) nejdéle.
    std::filesystem::last_write_time(path, std::filesystem::file_time_type::clock::now(), error);
    return true;
}

/** Smaže nejdéle nepoužité soubory stavu modelu nad [kMaxSavedStates]. */
void pruneStates(const ael_session *session) {
    std::error_code error;
    std::vector<std::pair<std::filesystem::file_time_type, std::filesystem::path>> states;
    const std::string prefix = session->stateName + "_";
    for (const auto &entry : std::filesystem::directory_iterator(std::filesystem::u8path(session->stateDir), error)) {
        const std::string name = entry.path().filename().u8string();
        const std::string suffix = kStateSuffix;
        if (name.size() > prefix.size() + suffix.size() && name.compare(0, prefix.size(), prefix) == 0 &&
            name.compare(name.size() - suffix.size(), suffix.size(), suffix) == 0) {
            states.emplace_back(entry.last_write_time(error), entry.path());
        }
    }
    if (states.size() <= kMaxSavedStates) return;
    std::sort(states.begin(), states.end(), [](const auto &a, const auto &b) { return a.first > b.first; });
    for (size_t i = kMaxSavedStates; i < states.size(); i++) std::filesystem::remove(states[i].second, error);
}

/**
 * Uloží paměť kontextu (právě spočítaný systémový prompt) do [path]: do `.part` a přejmenováním,
 * takže pád uprostřed zápisu nenechá rozepsaný soubor. Selhání jen zaloguje — příště se prompt
 * spočítá znovu.
 */
void saveState(ael_session *session, const std::filesystem::path &path) {
    std::error_code error;
    std::filesystem::create_directories(path.parent_path(), error);
    std::filesystem::path part = path;
    part += ".part";
    if (llama_state_seq_save_file(session->ctx, part.u8string().c_str(), 0, session->cached.data(),
                                  session->cached.size()) == 0) {
        LOGW("System prompt state could not be saved");
        std::filesystem::remove(part, error);
        return;
    }
    std::filesystem::rename(part, path, error);
    if (error) {
        std::filesystem::remove(part, error);
        return;
    }
    pruneStates(session);
}

/** Spočítá [tokens] od [from] do [to] po dávkách. `false` = selhalo a paměť je smazaná. */
bool decodeTokens(ael_session *session, const std::vector<llama_token> &tokens, size_t from, size_t to) {
    for (size_t i = from; i < to; i += kBatchSize) {
        const auto count = static_cast<int32_t>(std::min(to - i, static_cast<size_t>(kBatchSize)));
        if (llama_decode(session->ctx, llama_batch_get_one(const_cast<llama_token *>(tokens.data()) + i, count)) != 0) {
            // Paměť může mít půlku dávky; příště se začne načisto.
            llama_memory_clear(llama_get_memory(session->ctx), true);
            session->cached.clear();
            return false;
        }
        session->cached.insert(session->cached.end(), tokens.begin() + static_cast<std::ptrdiff_t>(i),
                               tokens.begin() + static_cast<std::ptrdiff_t>(i + static_cast<size_t>(count)));
    }
    return true;
}

/**
 * Další token odpovědi. S gramatikou jako `llama-server` (`common_sampler_sample`): token vybere
 * řetěz bez gramatiky a gramatika ověří jen jeho; celý slovník projde gramatikou, teprve když
 * vybraný token nepovolí, a vybírá se znovu. Gramatika přes celý slovník (Gemma 4: 262 tisíc
 * tokenů) stojí na malých jádrech telefonu desítky milisekund na každý token, a model, kterému
 * gramatika i systémový prompt říkají totéž, vybere povolený token skoro vždycky.
 */
llama_token sampleToken(ael_session *session) {
    if (session->grammar == nullptr) return llama_sampler_sample(session->sampler, session->ctx, -1);

    const float *logits = llama_get_logits_ith(session->ctx, -1);
    const int32_t vocabSize = llama_vocab_n_tokens(llama_model_get_vocab(session->model));
    auto &candidates = session->candidates;
    const auto fill = [&]() {
        candidates.resize(static_cast<size_t>(vocabSize));
        for (int32_t i = 0; i < vocabSize; i++) candidates[static_cast<size_t>(i)] = {i, logits[i], 0.0f};
        return llama_token_data_array{candidates.data(), candidates.size(), -1, false};
    };

    llama_token_data_array all = fill();
    llama_sampler_apply(session->sampler, &all);
    llama_token token = all.data[all.selected].id;

    llama_token_data single{token, 1.0f, 0.0f};
    llama_token_data_array one{&single, 1, -1, false};
    llama_sampler_apply(session->grammar, &one);
    if (one.data[0].logit == -INFINITY) {
        all = fill();
        llama_sampler_apply(session->grammar, &all);
        llama_sampler_apply(session->sampler, &all);
        token = all.data[all.selected].id;
    }
    llama_sampler_accept(session->grammar, token);
    llama_sampler_accept(session->sampler, token);
    return token;
}

}  // namespace

extern "C" {

void ael_init(void) {
    llama_log_set(logCallback, nullptr);
    llama_backend_init();
}

bool ael_has_gpu(void) {
    for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
        const auto type = ggml_backend_dev_type(ggml_backend_dev_get(i));
        if (type == GGML_BACKEND_DEVICE_TYPE_GPU || type == GGML_BACKEND_DEVICE_TYPE_IGPU) return true;
    }
    return false;
}

ael_session *ael_load(const char *path, int32_t nCtx, int32_t nThreads, int32_t nThreadsBatch, bool gpu,
                      const int32_t *cpus, int32_t nCpus, const char *stateDir) {
    llama_model_params modelParams = llama_model_default_params();
    // Výchozí je „všechny vrstvy na GPU, je-li nějaké"; na CPU se GPU musí vypnout výslovně, jinak
    // by model na Macu šel na Metal i tehdy, když ho aplikace po selhání GPU chce na CPU.
    // Nestačí na to vrstvy: prázdný seznam zařízení (jen ukončovací nullptr) GPU modelu vůbec
    // nedá a `op_offload` níž mu nedovolí poslat tam velké dávky vah z paměti CPU.
    ggml_backend_dev_t noDevices[] = {nullptr};
    if (!gpu) modelParams.devices = noDevices;
    modelParams.n_gpu_layers = gpu ? -1 : 0;
    llama_model *model = llama_model_load_from_file(path, modelParams);
    if (model == nullptr) return nullptr;

    llama_context_params ctxParams = llama_context_default_params();
    ctxParams.n_ctx = static_cast<uint32_t>(nCtx);
    ctxParams.n_batch = kBatchSize;
    ctxParams.n_ubatch = kBatchSize;
    // Generování (po jednom tokenu) a prompt (dávky) chtějí jiný počet vláken: generování stojí
    // na propustnosti paměti a vlákno na malém jádře ho brzdí, prompt je výpočet a bere všechna.
    ctxParams.n_threads = nThreads;
    ctxParams.n_threads_batch = nThreadsBatch;
    ctxParams.offload_kqv = gpu;
    ctxParams.op_offload = gpu;
#ifdef __ANDROID__
    // Flash attention na CPU telefonu zpomaluje generování s délkou kontextu: na Unisoc T765
    // (A76 + A55) při 600 tokenech v kontextu až na polovinu (Qwen3 0.6B 21 → 11 t/s, Gemma 4
    // E2B na dvou vláknech 4,4 → 2,1 t/s). AUTO ji na CPU zapne. Na x86 desktopu pomáhá, tam
    // zůstává AUTO; na GPU (Metal) taky.
    if (!gpu) ctxParams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
#endif
    llama_context *ctx = llama_init_from_model(model, ctxParams);
    if (ctx == nullptr) {
        llama_model_free(model);
        return nullptr;
    }
    auto *session = new ael_session();
    session->model = model;
    session->ctx = ctx;
    session->chatTemplate = parseTemplate(llama_model_chat_template(model, nullptr));
    if (stateDir != nullptr && *stateDir != '\0') {
        std::error_code error;
        const std::filesystem::path modelPath = std::filesystem::u8path(path);
        const auto size = static_cast<unsigned long long>(std::filesystem::file_size(modelPath, error));
        // V libc++ je čas souboru `__int128`; na otisk stačí dolních 64 bitů.
        const auto modified = static_cast<long long>(std::filesystem::last_write_time(modelPath, error).time_since_epoch().count());
        session->stateDir = stateDir;
        session->stateName = modelPath.filename().u8string();
        session->modelStamp = fnv1a(std::to_string(size) + ":" + std::to_string(modified) + ":" + std::to_string(nCtx));
    }
#if defined(__linux__)
    CPU_ZERO(&session->cpus);
    for (int32_t i = 0; cpus != nullptr && i < nCpus; i++) {
        if (cpus[i] >= 0 && cpus[i] < CPU_SETSIZE) {
            CPU_SET(cpus[i], &session->cpus);
            session->pinned = true;
        }
    }
#else
    (void) cpus;
    (void) nCpus;
#endif
    return session;
}

int32_t ael_start(ael_session *session, const char *systemBytes, size_t systemLength, const char *promptBytes,
                  size_t length, int32_t topK, float topP, float temperature, int32_t maxTokens, const char *grammar) {
    const PinnedThread pinned(session);
    const llama_vocab *vocab = llama_model_get_vocab(session->model);

    // Gramatika dřív než výpočet promptu: neplatná má selhat hned, ne po sekundách počítání.
    // Session ji převezme až konec funkce; kdo skončí dřív, ji uvolní tímhle.
    std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> grammarSampler(nullptr, llama_sampler_free);
    if (grammar != nullptr) {
        grammarSampler.reset(llama_sampler_init_grammar(vocab, grammar, "root"));
        if (grammarSampler == nullptr) {
            LOGE("Grammar could not be parsed");
            return -3;
        }
    }

    const std::string system = systemBytes != nullptr ? std::string(systemBytes, systemLength) : std::string();
    const std::string prompt = applyTemplate(session, system, std::string(promptBytes, length));

    const std::vector<llama_token> tokens = tokenize(vocab, prompt);
    if (tokens.empty()) return -2;
    const auto contextSize = static_cast<int32_t>(llama_n_ctx(session->ctx));
    if (static_cast<int32_t>(tokens.size()) + 1 >= contextSize) {
        LOGE("Prompt has %d tokens, context %d", static_cast<int>(tokens.size()), contextSize);
        return -1;
    }

    // Uložený systémový prompt: když ho paměť kontextu nemá (nový engine, předtím jiný systémový
    // prompt), načte se z disku místo výpočtu. Na telefonu je to rozdíl sekund proti desítkám.
    size_t boundary = 0;
    std::filesystem::path state;
    if (!session->stateDir.empty() && !system.empty()) {
        boundary = systemBoundary(session, system);
        if (boundary > 0 && boundary < tokens.size()) {
            state = statePath(session, system);
            if (commonPrefix(session->cached, tokens) < boundary) restoreState(session, state);
        } else {
            boundary = 0;
        }
    }

    // Prefix cache: společný začátek s minulým promptem (typicky systémový prompt a starší tahy
    // konverzace) se nepočítá znovu. Na telefonu je to rozdíl desítek sekund u dlouhého promptu.
    const size_t reused = reuseCachedPrefix(session, tokens);
    std::error_code error;
    const bool save = boundary > 0 && reused < boundary && !std::filesystem::exists(state, error);
    // Ukládá se jen systémový prompt: počítá se do hranice, uloží a pak teprve zpráva uživatele.
    if (!decodeTokens(session, tokens, reused, save ? boundary : tokens.size())) return -2;
    if (save) saveState(session, state);
    if (save && !decodeTokens(session, tokens, boundary, tokens.size())) return -2;

    if (session->sampler != nullptr) llama_sampler_free(session->sampler);
    session->sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (session->grammar != nullptr) llama_sampler_free(session->grammar);
    session->grammar = grammarSampler.release();
    llama_sampler_chain_add(session->sampler, llama_sampler_init_top_k(topK));
    llama_sampler_chain_add(session->sampler, llama_sampler_init_top_p(topP, 1));
    llama_sampler_chain_add(session->sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(session->sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    session->generated = 0;
    session->maxTokens = std::min(maxTokens, contextSize - static_cast<int32_t>(tokens.size()) - 1);
    session->finished = false;
    session->pending.clear();
    return 0;
}

int32_t ael_next(ael_session *session, const char **out) {
    if (session->finished) return -1;
    const PinnedThread pinned(session);
    const llama_vocab *vocab = llama_model_get_vocab(session->model);

    if (session->generated >= session->maxTokens) {
        session->finished = true;
        return -1;
    }
    llama_token token = sampleToken(session);
    if (llama_vocab_is_eog(vocab, token)) {
        session->finished = true;
        return -1;
    }
    session->generated++;

    char piece[256];
    const int32_t length = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
    if (length > 0) session->pending.append(piece, static_cast<size_t>(length));

    if (llama_decode(session->ctx, llama_batch_get_one(&token, 1)) != 0) {
        LOGE("Decoding a generated token failed");
        session->finished = true;
        llama_memory_clear(llama_get_memory(session->ctx), true);
        session->cached.clear();
    } else {
        session->cached.push_back(token);
    }

    const size_t complete = completeUtf8Prefix(session->pending);
    session->out.assign(session->pending, 0, complete);
    session->pending.erase(0, complete);
    *out = session->out.data();
    return static_cast<int32_t>(session->out.size());
}

void ael_forget(ael_session *session) {
    llama_memory_clear(llama_get_memory(session->ctx), true);
    session->cached.clear();
    session->boundarySystem.clear();
    session->boundary = 0;
    session->finished = true;
    session->pending.clear();
    session->out.clear();
}

void ael_free(ael_session *session) {
    if (session == nullptr) return;
    if (session->sampler != nullptr) llama_sampler_free(session->sampler);
    if (session->grammar != nullptr) llama_sampler_free(session->grammar);
    llama_free(session->ctx);
    llama_model_free(session->model);
    delete session;
}

}  // extern "C"
