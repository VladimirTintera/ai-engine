package eu.tintera.ai.llamacpp

import kotlin.test.Test
import kotlin.test.assertEquals

class CpuThreadsTest {

    @Test
    fun twoBigAndSixLittleCoresGenerateOnTheBigOnes() {
        // Unisoc T765: 6× A55 2,13 GHz a 2× A76 2,3 GHz.
        val freqs = List(6) { 2_132_000L } + List(2) { 2_301_000L }
        assertEquals(CpuThreads(decode = 2, batch = 8), CpuThreads.android(8, freqs))
    }

    @Test
    fun primeBigAndLittleClustersGenerateOnAllButTheLittleOnes() {
        // 1 + 3 + 4 (Snapdragon 8 Gen 1 a podobné).
        val freqs = List(4) { 1_785_600L } + List(3) { 2_496_000L } + 3_000_000L
        assertEquals(CpuThreads(decode = 4, batch = 8), CpuThreads.android(8, freqs))
    }

    @Test
    fun singleFastCoreStillGetsTwoThreads() {
        val freqs = List(7) { 1_800_000L } + 2_800_000L
        assertEquals(CpuThreads(decode = 2, batch = 8), CpuThreads.android(8, freqs))
    }

    @Test
    fun sameCoresOrUnknownFrequenciesUseHalfOfTheCores() {
        assertEquals(CpuThreads(decode = 2, batch = 4), CpuThreads.android(4, List(4) { 2_000_000L }))
        assertEquals(CpuThreads(decode = 4, batch = 8), CpuThreads.android(8, emptyList()))
    }

    @Test
    fun manyCoresAreCapped() {
        val freqs = List(4) { 2_000_000L } + List(6) { 3_000_000L }
        assertEquals(CpuThreads(decode = 4, batch = 8), CpuThreads.android(10, freqs))
    }

    @Test
    fun desktopUsesHalfOfTheLogicalCoresForBoth() {
        assertEquals(CpuThreads(decode = 8, batch = 8), CpuThreads.desktop(24))
        assertEquals(CpuThreads(decode = 2, batch = 2), CpuThreads.desktop(2))
    }
}
