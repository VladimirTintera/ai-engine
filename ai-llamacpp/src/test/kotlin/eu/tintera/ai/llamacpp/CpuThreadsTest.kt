package eu.tintera.ai.llamacpp

import kotlin.test.Test
import kotlin.test.assertEquals

class CpuThreadsTest {

    /** Unisoc T765: jádra 0–5 jsou A55 2,13 GHz, 6–7 A76 2,3 GHz. */
    private val t765 = byCore(List(6) { 2_132_000L } + List(2) { 2_301_000L })

    @Test
    fun twoBigAndSixLittleCoresGenerateOnTheBigOnes() {
        assertEquals(CpuThreads(decode = 2, batch = 8), CpuThreads.android(8, t765))
    }

    @Test
    fun primeBigAndLittleClustersGenerateOnAllButTheLittleOnes() {
        // 1 + 3 + 4 (Snapdragon 8 Gen 1 a podobné).
        val freqs = byCore(List(4) { 1_785_600L } + List(3) { 2_496_000L } + 3_000_000L)
        assertEquals(CpuThreads(decode = 4, batch = 8), CpuThreads.android(8, freqs))
    }

    @Test
    fun singleFastCoreStillGetsTwoThreads() {
        val freqs = byCore(List(7) { 1_800_000L } + 2_800_000L)
        assertEquals(CpuThreads(decode = 2, batch = 8), CpuThreads.android(8, freqs))
    }

    @Test
    fun sameCoresOrUnknownFrequenciesUseHalfOfTheCores() {
        assertEquals(CpuThreads(decode = 2, batch = 4), CpuThreads.android(4, byCore(List(4) { 2_000_000L })))
        assertEquals(CpuThreads(decode = 4, batch = 8), CpuThreads.android(8, emptyMap()))
    }

    @Test
    fun manyCoresAreCapped() {
        val freqs = byCore(List(4) { 2_000_000L } + List(6) { 3_000_000L })
        assertEquals(CpuThreads(decode = 4, batch = 8), CpuThreads.android(10, freqs))
    }

    @Test
    fun sameAllowedCoresGenerateOnAllOfThem() {
        // Rozpoznávání řeči drží A76, model dostal šest A55; generování roste až do šesti vláken.
        assertEquals(CpuThreads(decode = 6, batch = 6), CpuThreads.android(8, t765, allowed = (0..5).toSet()))
    }

    @Test
    fun bigCoresOnlyUseAllOfThemForBoth() {
        assertEquals(CpuThreads(decode = 2, batch = 2), CpuThreads.android(8, t765, allowed = setOf(6, 7)))
    }

    @Test
    fun mixedAllowedCoresGenerateOnTheFastOnes() {
        assertEquals(CpuThreads(decode = 2, batch = 4), CpuThreads.android(8, t765, allowed = setOf(4, 5, 6, 7)))
    }

    @Test
    fun threadsNeverOutnumberTheAllowedCores() {
        assertEquals(CpuThreads(decode = 1, batch = 1), CpuThreads.android(8, t765, allowed = setOf(7)))
    }

    @Test
    fun allowedCoresThatDoNotExistAreIgnored() {
        assertEquals(CpuThreads(decode = 2, batch = 2), CpuThreads.android(8, t765, allowed = setOf(6, 7, 42)))
        // Ani jedno neexistuje: jako bez omezení (nativní strana masku stejně nepřijme).
        assertEquals(CpuThreads(decode = 2, batch = 8), CpuThreads.android(8, t765, allowed = setOf(42)))
    }

    @Test
    fun desktopUsesHalfOfTheLogicalCoresForBoth() {
        assertEquals(CpuThreads(decode = 8, batch = 8), CpuThreads.desktop(24))
        assertEquals(CpuThreads(decode = 2, batch = 2), CpuThreads.desktop(2))
    }

    @Test
    fun desktopWithAllowedCoresUsesEachOfThem() {
        assertEquals(CpuThreads(decode = 4, batch = 4), CpuThreads.pinned(4))
        assertEquals(CpuThreads(decode = 1, batch = 1), CpuThreads.pinned(0))
        assertEquals(CpuThreads(decode = 8, batch = 8), CpuThreads.pinned(16))
    }

    private fun byCore(freqs: List<Long>): Map<Int, Long> = freqs.withIndex().associate { (core, freq) -> core to freq }
}
