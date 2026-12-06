package com.ditchoom.http.h2.fuzz

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Every seed of the fuzz corpus through the fuzz target: a finding once kept in the corpus stays fixed. */
class H2CorpusTest {
    @Test
    fun everySeedHoldsTheInvariants() {
        val seeds = File("fuzz/corpus/h2-client").listFiles().orEmpty().filter { it.isFile }
        assertTrue(seeds.size >= 10, "seeds: ${seeds.size}")
        for (seed in seeds) {
            val bytes = seed.readBytes()
            try {
                H2ClientFuzzer.fuzzerTestOneInput(bytes.copyOf())
            } catch (e: Throwable) {
                throw AssertionError("${seed.name} as found", e)
            }
            // Every mode and split offset the first byte can pick, on the same server bytes.
            for (pick in 0 until 16) {
                bytes[0] = pick.toByte()
                try {
                    H2ClientFuzzer.fuzzerTestOneInput(bytes)
                } catch (e: Throwable) {
                    throw AssertionError("${seed.name} pick $pick", e)
                }
            }
        }
    }
}
