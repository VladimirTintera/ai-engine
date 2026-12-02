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
 * Aplikace, která souběžně počítá, má modelu nechat jádra volná (`taskset`, afinita vláken).
 */
internal data class CpuThreads(val decode: Int, val batch: Int) {

    companion object {

        /** Pro tenhle stroj: na Androidu podle velkých a malých jader, na desktopu polovina jader. */
        fun forThisMachine(android: Boolean): CpuThreads {
            val cores = Runtime.getRuntime().availableProcessors()
            return if (android) android(cores, maxFrequencies()) else desktop(cores)
        }

        /**
         * Telefon: generování na rychlejších jádrech (všechna kromě nejpomalejšího clusteru),
         * 2 až 4; prompt na všech jádrech, nejvýš 8. Když jsou všechna jádra stejná nebo
         * frekvence nejde přečíst, generuje se jako dřív na polovině jader.
         *
         * [maxFrequenciesKhz] je `cpuinfo_max_freq` každého jádra (prázdné = neznámé).
         */
        fun android(cores: Int, maxFrequenciesKhz: List<Long>): CpuThreads {
            val batch = cores.coerceIn(2, 8)
            val slowest = maxFrequenciesKhz.minOrNull()
            val fast = if (slowest == null) 0 else maxFrequenciesKhz.count { it > slowest }
            val decode = if (fast > 0) fast.coerceIn(2, 4) else (cores / 2).coerceIn(2, 4)
            return CpuThreads(decode = decode.coerceAtMost(batch), batch = batch)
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

        /** `cpuinfo_max_freq` všech jader z sysfs; prázdné, když nejde přečíst. */
        private fun maxFrequencies(): List<Long> = runCatching {
            File("/sys/devices/system/cpu").listFiles { file -> CPU.matches(file.name) }.orEmpty()
                .mapNotNull { File(it, "cpufreq/cpuinfo_max_freq").takeIf(File::canRead)?.readText()?.trim()?.toLongOrNull() }
        }.getOrDefault(emptyList())

        private val CPU = Regex("cpu\\d+")
    }
}
