// C API nad llama.cpp, které sdílí všechny platformy: JNI most pro Android a desktop
// (`ai_engine_llama_jni.cpp`) a cinterop Kotlin/Native na iOS (:ai-llamacpp-ios).
//
// Text jde dovnitř i ven jako bajty UTF-8 s délkou, ne jako řetězec ukončený nulou: odpověď se
// vydává po tokenech a znak UTF-8 se může rozdělit mezi dva (`ael_next` drží neúplný konec).

#ifndef AI_ENGINE_LLAMA_H
#define AI_ENGINE_LLAMA_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** Načtený model s kontextem. Konverzace jde jedna po druhé (aplikace drží zámek enginu). */
typedef struct ael_session ael_session;

/** Jednou za proces, před vším ostatním: logování a backendy llama.cpp. */
void ael_init(void);

/** Má build GPU backend (Metal) a našel zařízení? Po `ael_init`, nic nenačítá. */
bool ael_has_gpu(void);

/**
 * Načte model z [path] (UTF-8, ukončené nulou). [n_threads] vláken generuje odpověď,
 * [n_threads_batch] počítá prompt. [gpu] = všechny vrstvy na GPU; jinak se GPU nepoužije vůbec.
 *
 * [state_dir] (UTF-8, ukončené nulou) = adresář, kam se ukládá spočítaný systémový prompt
 * (`<soubor modelu>_<otisk>.llamastate`, viz `ael_start`); `NULL` = neukládá se. Systém ho smí
 * uklidit: chybějící nebo nečitelný soubor znamená jen, že se systémový prompt spočítá znovu.
 *
 * [cpus] ([n_cpus] čísel jader jako v `/sys/devices/system/cpu/cpuN`) = výpočet jen na těchhle
 * jádrech; `NULL` nebo 0 = kdekoli. Jen na Linuxu a Androidu, jinde se přejde; když systém masku
 * nepřijme (žádné z jader procesu nepatří), počítá se bez ní.
 *
 * `NULL`, když se model načíst nepodařilo.
 */
ael_session *ael_load(const char *path, int32_t n_ctx, int32_t n_threads, int32_t n_threads_batch, bool gpu,
                      const int32_t *cpus, int32_t n_cpus, const char *state_dir);

/**
 * Začne odpověď na [prompt] ([length] bajtů UTF-8) v nové konverzaci se systémovým promptem
 * [system] ([system_length] bajtů UTF-8; `NULL` = bez něj): obojí zabalí do šablony modelu
 * (systémový tah a zpráva uživatele) a spočítá. Z paměti kontextu převezme společný začátek s minulým promptem i odpovědí
 * (prefix cache), zbytek paměti smaže — odpověď je stejná jako v prázdném kontextu, až na
 * zaokrouhlení z jinak rozdělených dávek.
 *
 * Spočítaný systémový prompt se uloží do `state_dir` (jen on, zpráva uživatele ne) a engine, který
 * ho v paměti nemá (po načtení modelu, po jiném systémovém promptu), ho odtamtud načte místo
 * výpočtu.
 *
 * [grammar] (GBNF, UTF-8 ukončené nulou, kořen `root`) omezí odpověď: model smí napsat jen to, co
 * gramatika povolí, a skončí, jakmile je odpověď celá. `NULL` = volný text.
 *
 * 0 = v pořádku, −1 dlouhý prompt, −2 dekódování selhalo, −3 neplatná gramatika.
 */
int32_t ael_start(ael_session *session, const char *system, size_t system_length, const char *prompt, size_t length,
                  int32_t top_k, float top_p, float temperature, int32_t max_tokens, const char *grammar);

/**
 * Další kus odpovědi: do [out] dá ukazatel na bajty UTF-8 (platí do dalšího volání) a vrátí jejich
 * počet — 0, když token ještě nedotvořil znak. −1 na konci (konec věty modelu, strop tokenů,
 * plný kontext nebo chyba).
 */
int32_t ael_next(ael_session *session, const char **out);

/**
 * Zapomene prompty v paměti kontextu (poslední prompt i odpověď, systémový prompt), model zůstane
 * načtený. Další `ael_start` počítá od začátku, nebo načte uložený systémový prompt; soubory
 * v `state_dir` maže volající. Pro odhlášení uživatele.
 */
void ael_forget(ael_session *session);

/** Uvolní model i kontext. `NULL` nic nedělá. */
void ael_free(ael_session *session);

#ifdef __cplusplus
}
#endif

#endif  // AI_ENGINE_LLAMA_H
