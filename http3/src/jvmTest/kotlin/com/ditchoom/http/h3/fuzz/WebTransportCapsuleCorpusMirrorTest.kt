package com.ditchoom.http.h3.fuzz

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The corpus directory (Jazzer's seeds) and the list [WebTransportCapsuleCorpusTests] replays everywhere are the same bytes. */
class WebTransportCapsuleCorpusMirrorTest {
    @Test
    fun theCommonSeedListIsTheCorpusDirectory() {
        val onDisk =
            File(
                "fuzz/corpus/wt-capsule",
            ).listFiles().orEmpty().filter { it.isFile }.associate { it.name to it.readBytes().toHex() }
        assertEquals(onDisk.toSortedMap(), WebTransportCapsuleCorpusTests.SEEDS.toMap().toSortedMap())
    }

    private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
}
