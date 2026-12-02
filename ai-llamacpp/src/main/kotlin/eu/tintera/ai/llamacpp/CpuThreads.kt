package eu.tintera.ai.llamacpp

import java.io.File

/**
 * Kolik vláken dá llama.cpp na CPU: [decode] generuje odpověď po jednom tokenu, [batch] počítá
 * prompt po dávkách. Každé chce jiný počet, protože generování stojí na propustnosti paměti
 * a pomalé vlákno brzdí ostatní, kdežto prompt je výpočet, kterému pomůže každé jádro.
 *
 * Změřené na Unisoc T765 (2× A76 + 6× A55), llama-bench, Q4_K_M:
 *
 * | Model | generování 2 / 4 / 8 vláken | prompt 2 / 4 / 8 vláken |
 * |---|---|---|
 * | Qwen3 0.6B | 25 / 20 / 19,5 t/s | 73 / 74 / 108 t/s |
 * | Qwen3 4B | 4,6 / 3,8 / 3,8 t/s | 12 / 13 / 15 t/s |
 * | Gemma 4 E4B | 3,5 / 3,0 / 2,9 t/s | 14 / 16 / 22 t/s |
 *
 * Dřívější „polovina jader, 2 až 4" dala na tomhle čipu 4 vlákna, tedy nejpomalejší generování
 * a polovinu rychlosti promptu.
 *
 * Pozor na souběh: ggml čeká na všechna vlákna na bariérách, takže když jádra drží jiný výpočet
 * (rozpoznávání řeči ve vedlejším vlákně), prompt na všech jádrech se zastaví na desítky sekund.
 * Aplikace, která souběžně počítá, dá modelu vlastní jádra (`LlmEngineConfig.cpuCores`); vlákna
 * se pak počítají jen z nich.
 */
internal data class CpuThreads(val decode: Int, val batch: Int) {

    companion object {

        /**
         * Pro tenhle stroj: na Androidu podle velkých a malých jader, na desktopu polovina jader.
         * [allowed] = jádra, na která aplikace výpočet připnula (`LlmEngineConfig.cpuCores`); vlákna
         * se pak počítají jen z nich.
         */
        fun forThisMachine(android: Boolean, allowed: Set<Int>? = null): CpuThreads {
            val cores = Runtime.getRuntime().availableProcessors()
            return when {
                android -> android(cores, maxFrequencies(), allowed)
                allowed != null -> pinned(allowed.count { it in 0 until cores })
                else -> desktop(cores)
            }
        }

        /**
         * Telefon: generování na rychlejších jádrech (všechna kromě nejpomalejšího clusteru),
         * 2 až 4; prompt na všech jádrech, nejvýš 8. Když jsou všechna jádra stejná nebo
         * frekvence nejde přečíst, generuje se jako dřív na polovině jader.
         *
         * S [allowed] jen v rámci povolených jader: když jsou různě rychlá, generuje se na těch
         * rychlejších; když jsou stejná, na všech — připnutý výpočet je má pro sebe a slabá jádra
         * generování nezvládnou paměťově utlumit. Gemma 4 E2B na šesti A55 T765 (taskset, kontext
         * 400 tokenů): 2 / 3 / 4 / 5 / 6 vláken = 3,0 / 4,0 / 4,6 / 4,9 / 5,0 t/s. Vláken není
         * víc než jader — na připnutém výpočtu by se o jádro přetahovala.
         *
         * [maxFrequenciesKhz] je `cpuinfo_max_freq` podle čísla jádra (prázdné = neznámé).
         */
        fun android(cores: Int, maxFrequenciesKhz: Map<Int, Long>, allowed: Set<Int>? = null): CpuThreads {
            // Jádra, která neexistují, nic nepočítají; bez jediného existujícího jako bez omezení
            // (nativní strana takovou masku stejně nepřijme).
            val pinned = allowed?.filterTo(HashSet()) { it in 0 until cores }?.takeIf { it.isNotEmpty() }
            val usable = pinned?.size ?: cores
            val freqs = if (pinned == null) maxFrequenciesKhz.values else maxFrequenciesKhz.filterKeys { it in pinned }.values
            val batch = usable.coerceIn(if (pinned == null) 2 else 1, 8)
            val slowest = freqs.minOrNull()
            val fast = if (slowest == null) 0 else freqs.count { it > slowest }
            val decode = when {
                fast > 0 -> fast.coerceIn(2, 4)
                pinned != null -> usable
                else -> (usable / 2).coerceIn(2, 4)
            }
            return CpuThreads(decode = decode.coerceAtMost(batch), batch = batch)
        }

        /** Desktop s jádry od aplikace: každé jádro jedno vlákno, nejvýš 8. */
        fun pinned(cores: Int): CpuThreads {
            val threads = cores.coerceIn(1, 8)
            return CpuThreads(decode = threads, batch = threads)
        }

        /**
         * Desktop: polovina logických jader, 2 až 8, pro obojí. Polovina je zhruba počet fyzických
         * jader (Intel a AMD mají dvě vlákna na jádro, Apple Silicon půlku úsporných jader), strop 8
         * drží výpočet pryč od úsporných jader velkých procesorů a nechá stroj použitelný.
         */
        fun desktop(cores: Int): CpuThreads {
            val threads = (cores / 2).coerceIn(2, 8)
            return CpuThreads(decode = threads, batch = threads)
        }

        /** `cpuinfo_max_freq` všech jader z sysfs podle čísla jádra; prázdné, když nejde přečíst. */
        private fun maxFrequencies(): Map<Int, Long> = runCatching {
            File("/sys/devices/system/cpu").listFiles { file -> CPU.matches(file.name) }.orEmpty()
                .mapNotNull { dir ->
                    val freq = File(dir, "cpufreq/cpuinfo_max_freq").takeIf(File::canRead)?.readText()?.trim()?.toLongOrNull()
                    freq?.let { CPU.matchEntire(dir.name)!!.groupValues[1].toInt() to it }
                }
                .toMap()
        }.getOrDefault(emptyMap())

        private val CPU = Regex("cpu(\\d+)")
    }
}
