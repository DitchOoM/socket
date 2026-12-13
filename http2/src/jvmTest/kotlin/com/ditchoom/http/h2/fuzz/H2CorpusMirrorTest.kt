package com.ditchoom.http.h2.fuzz

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The corpus directory (Jazzer's seeds) and the list [H2CorpusTest] replays on every platform are the same bytes. */
class H2CorpusMirrorTest {
    @Test
    fun theCommonSeedListIsTheCorpusDirectory() {
        val onDisk =
            File(
                "fuzz/corpus/h2-client",
            ).listFiles().orEmpty().filter { it.isFile }.associate { it.name to it.readBytes().toHex() }
        assertEquals(onDisk.toSortedMap(), H2CorpusTest.SEEDS.toMap().toSortedMap())
    }

    private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
}
