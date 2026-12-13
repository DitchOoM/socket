package com.ditchoom.http.h2.fuzz

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every seed of the fuzz corpus through the fuzz target, on every platform: a finding once kept in the corpus stays
 * fixed. [SEEDS] mirrors `http2/fuzz/corpus/h2-client`; `H2CorpusMirrorTest` (jvmTest) fails if the directory and this
 * list differ, so a crasher added to the corpus is added here too.
 */
class H2CorpusTest {
    @Test
    fun everySeedHoldsTheInvariants() {
        assertTrue(SEEDS.size >= 10, "seeds: ${SEEDS.size}")
        for ((name, hex) in SEEDS) {
            val bytes = hexBytes(hex)
            try {
                H2ClientFuzzTarget.oneInput(bytes.copyOf())
            } catch (e: Throwable) {
                throw AssertionError("$name as found", e)
            }
            // Every mode and split offset the first byte can pick, on the same server bytes.
            for (pick in 0 until 16) {
                bytes[0] = pick.toByte()
                try {
                    H2ClientFuzzTarget.oneInput(bytes)
                } catch (e: Throwable) {
                    throw AssertionError("$name pick $pick", e)
                }
            }
        }
    }

    companion object {
        fun hexBytes(s: String): ByteArray =
            ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

        val SEEDS: List<Pair<String, String>> =
            listOf(
                "continuation" to "00000001010000000001880000050904000000010001610162000000000100000001",
                "get-body" to "04000013010400000001885f106170706c69636174696f6e2f6a736f6e00000500000000000168656c6c6f00000100010000000121",
                "get-ok" to "0000000101050000000188",
                "goaway" to "0000000b0700000000000000000000000000627965",
                "goaway-debug-not-utf8" to "0000000b07000000000000000000000000266279941a00000065",
                "hpack-block" to "033fe11f828684be",
                "huffman-dynamic" to
                    "00000036010500000001488264025885aec3771a4b6196d07abe941054d444a8200595040b8166e082a62d1bff6e919d29ad171863c78f0b97c8e9ae82ae43d3",
                "obs-text-value" to "000000010100000000018800000509040000000100016101fb869e00000000000001",
                "padded-priority" to "00000009012c000000010200000000108800000000050200000000010000000010000003000900000001017800",
                "ping-window-settings" to
                    "0100000806000000000031323334353637380000040800000000000000006400000c04000000000000040000000a000100000000",
                "post-trailers" to "01000001010400000001880000020000000000016f6b0000090105000000010005782d73756d0139",
                "raw-preface" to "0200000004000000000000000004010000000000000101050000000188",
                "rst" to "0000000403000000000100000007",
                "static-index-61" to "fb0300bdbdbdbdbdbdbdbdbdbdbdbdbdbdbdbd4002800000690000",
                "truncated-after-our-finish" to "0000000b07000000000000000000070000000000000000005847455465",
            )
    }
}
