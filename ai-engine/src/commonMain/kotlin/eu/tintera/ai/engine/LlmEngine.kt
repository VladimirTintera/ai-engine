package eu.tintera.ai.engine

import kotlinx.coroutines.flow.Flow

/**
 * Runtime jazykového modelu, který počítá v našem procesu (LiteRT-LM). Stahování souboru modelu,
 * stav pro obrazovku a výběr modelu jsou věc vrstvy nad ním (`LiteRtOnDeviceAi` v :ai-core);
 * tady je jen to, co se nad souborem děje uvnitř runtime.
 *
 * Implementace na JVM musí mít veřejný konstruktor bez parametrů: aplikace ji vytváří reflexí podle
 * jména ([LITERT_ENGINE_FACTORY]), protože na Androidu může ležet v modulu, který se doinstaluje
 * z Google Play až na požádání, a základ aplikace na jeho třídy při překladu nevidí. Na iOS
 * reflexe není a runtime je v aplikaci vždycky: továrnu aplikace vytvoří sama a předá ji přímo.
 */
interface LlmEngineFactory {

    /**
     * Načte model a vrátí připravený engine. Drahé (sekundy, gigabajty RAM) a blokující; volá
     * se mimo hlavní vlákno. Vyhodí, když model na [LlmEngineConfig.backend] nejde načíst —
     * volající pak zkusí jiný backend.
     */
    fun open(config: LlmEngineConfig): LlmEngine
}

/** Na čem model počítá. Zvuk jde vždycky přes CPU, obraz přes týž backend jako text. */
enum class LlmBackend { Gpu, Cpu }

/**
 * @property audio engine bude umět zvukový vstup (přepis hlasovky).
 * @property vision engine bude umět jeden obrázek ke zprávě (popis fotky).
 * @property maxNumTokens velikost KV keše, tedy vstup a výstup DOHROMADY.
 * @property cacheDir kam smí runtime uložit model přeložený pro procesor (LiteRT-LM) nebo spočítaný
 *   systémový prompt (llama.cpp); systém ho smí uklidit. Jména souborů začínají jménem souboru
 *   modelu, aby se smazaly s ním.
 * @property cpuCores jádra procesoru (čísla jako v `/sys/devices/system/cpu/cpuN`), na kterých smí
 *   počítat výpočet na CPU; `null` = kdekoli, jak rozhodne systém. Pro aplikaci, která vedle modelu
 *   souběžně počítá něco dalšího (rozpoznávání řeči): bez rozdělení jader čeká pool vláken modelu
 *   na bariérách na vlákna, která drží cizí výpočet, a rozhodnutí se z vteřiny protáhne na desítky
 *   sekund. Je to optimalizace, ne podmínka správnosti — runtime, který vlákna připnout neumí
 *   (LiteRT-LM, llama.cpp mimo Linux a Android), ji přejde. Počet vláken se odvodí z těchhle jader.
 */
class LlmEngineConfig(
    val modelPath: String,
    val backend: LlmBackend,
    val audio: Boolean,
    val vision: Boolean,
    val maxNumTokens: Int,
    val cacheDir: String,
    val cpuCores: Set<Int>? = null,
)

/** Načtený model. Drží gigabajty paměti, dokud se nezavře. */
interface LlmEngine : AutoCloseable {

    /** Nová konverzace bez historie; jedna na dotaz. */
    fun conversation(sampling: LlmSampling): LlmConversation

    /**
     * Nová konverzace se systémovým promptem [systemPrompt]: pokyny, které zůstávají stejné napříč
     * dotazy (role, katalog povelů, formát odpovědi). `null` = jako [conversation] bez něj.
     *
     * Runtime si smí jeho výpočet pamatovat a u dalších konverzací se stejným [systemPrompt] ho
     * nepočítat znovu. Výchozí implementace ho jen vloží před text první zprávy. Runtime, který
     * šablonu modelu skládá sám, ho má dát do systémového tahu: model pokyn ve zprávě uživatele
     * bere slaběji (Gemma 4 E2B na povelech spouštěla akci u 22 % vět, které povel nebyly, místo
     * 0,4 %). llama.cpp ho tak vykreslí a společný začátek najde prefix cache v `ael_start`;
     * LiteRT-LM ho dá do `systemInstruction`, spočítá jednou do základní konverzace a pro každý
     * dotaz ji naklonuje.
     */
    fun conversation(sampling: LlmSampling, systemPrompt: String?): LlmConversation =
        if (systemPrompt == null) conversation(sampling) else SystemPromptConversation(conversation(sampling), systemPrompt)

    /**
     * Zapomene prompty, které si engine drží mezi konverzacemi (llama.cpp: paměť kontextu
     * s posledním promptem a odpovědí; LiteRT-LM: spočítanou základní konverzaci se systémovým
     * promptem). Model zůstane načtený; další dotaz počítá od začátku. Pro odhlášení uživatele.
     * Výchozí nic: engine, který si mezi konverzacemi nic nedrží.
     */
    fun forget() {}
}

/**
 * Konverzace, která [systemPrompt] vloží před text první zprávy (oddělený prázdným řádkem). Další
 * zprávy jdou beze změny — systémový prompt už v historii konverzace je.
 */
private class SystemPromptConversation(
    private val delegate: LlmConversation,
    private val systemPrompt: String,
) : LlmConversation {

    private var sent = false

    override fun send(content: List<LlmContent>, maxOutputTokens: Int?): Flow<String> {
        if (sent) return delegate.send(content, maxOutputTokens)
        sent = true
        val firstText = content.indexOfFirst { it is LlmContent.Text }
        val withSystem = if (firstText < 0) {
            listOf(LlmContent.Text(systemPrompt)) + content
        } else {
            content.mapIndexed { i, part ->
                if (i == firstText) LlmContent.Text("$systemPrompt\n\n${(part as LlmContent.Text).text}") else part
            }
        }
        return delegate.send(withSystem, maxOutputTokens)
    }

    override fun cancel() = delegate.cancel()

    override fun close() = delegate.close()
}

/**
 * Jak model vybírá tokeny odpovědi.
 *
 * @property grammar gramatika GBNF (formát llama.cpp, kořenové pravidlo `root`), do které se
 *   odpověď musí vejít — model pak smí napsat jen to, co gramatika povolí, a skončí, jakmile je
 *   odpověď celá. Pro odpovědi s pevným tvarem (výběr povelu, ano/ne), kde by volný text bylo
 *   potřeba dál parsovat a hlídat. `null` = volný text. Runtime, který odpověď omezit neumí
 *   (LiteRT-LM), takovou konverzaci odmítne ([UnsupportedOperationException]) — tiše ji pustit
 *   bez gramatiky by vrátilo text, se kterým volající nepočítá. Neplatná gramatika selže až při
 *   [LlmConversation.send] ([IllegalArgumentException]).
 */
data class LlmSampling(val topK: Int, val topP: Double, val temperature: Double, val grammar: String? = null)

interface LlmConversation : AutoCloseable {

    /**
     * Pošle zprávu a vrací PŘÍRŮSTKY odpovědi (ne celý text). Přemýšlení modelu je vypnuté.
     * [maxOutputTokens] `null` = bez stropu od nás.
     */
    fun send(content: List<LlmContent>, maxOutputTokens: Int? = null): Flow<String>

    /** Zastaví generování, které ještě běží; zrušený collector by ho jinak nechal dopočítat. */
    fun cancel()
}

/** Kus zprávy pro model. */
sealed interface LlmContent {
    class Text(val text: String) : LlmContent

    /** WAV 16 kHz mono 16 bitů, nejvýš 30 s. */
    class Audio(val wav: ByteArray) : LlmContent

    /** PNG. */
    class Image(val png: ByteArray) : LlmContent
}

/**
 * Jméno implementace nad LiteRT-LM (:ai-litert). Keep pravidlo pro R8 nese :ai-core
 * (`consumer-rules.pro`), aplikace ho psát nemusí.
 */
const val LITERT_ENGINE_FACTORY = "eu.tintera.ai.litert.LiteRtEngineFactory"

/** Jméno implementace nad llama.cpp (:ai-llamacpp); keep pravidlo jako u [LITERT_ENGINE_FACTORY]. */
const val LLAMACPP_ENGINE_FACTORY = "eu.tintera.ai.llamacpp.LlamaCppEngineFactory"

/**
 * Nativní knihovna llama.cpp (`libai_engine_llama.so`, `ai_engine_llama.dll`…), jak ji staví
 * :ai-llamacpp-android a :ai-llamacpp-desktop. Na Androidu s Google Play ji aplikace předává
 * `PlayLiteRtRuntime` (načte se ze součásti dřív než runtime; přibalenou si runtime načte sám),
 * na desktopu podle ní `DesktopLiteRtPlatform` pozná, jestli je v balíčku.
 */
const val LLAMACPP_NATIVE_LIBRARY = "ai_engine_llama"
