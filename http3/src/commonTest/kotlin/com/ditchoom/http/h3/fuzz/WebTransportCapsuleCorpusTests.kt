package com.ditchoom.http.h3.fuzz

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every seed of the WebTransport capsule fuzz corpus through the fuzz target, on every platform: a finding kept in the
 * corpus stays fixed. [SEEDS] mirrors `http3/fuzz/corpus/wt-capsule`; `WebTransportCapsuleCorpusMirrorTest` (jvmTest)
 * fails if the directory and this list differ.
 */
class WebTransportCapsuleCorpusTests {
    @Test
    fun everySeedParsesOrIsRefusedWithATypedError() {
        assertTrue(SEEDS.size >= 10, "seeds: ${SEEDS.size}")
        for ((name, hex) in SEEDS) {
            try {
                WebTransportCapsuleTarget.oneInput(hexBytes(hex))
            } catch (e: Throwable) {
                throw AssertionError("wt-capsule seed '$name' as found", e)
            }
        }
    }

    @Test
    fun theSeedNamesAreDistinct() {
        assertEquals(SEEDS.size, SEEDS.map { it.first }.toSet().size)
    }

    companion object {
        fun hexBytes(s: String): ByteArray =
            ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

        val SEEDS: List<Pair<String, String>> =
            listOf(
                "close-code0-noreason" to "68430400000000",
                "close-code1-reason-hi" to "684306000000016869",
                "close-then-drain-multi" to "684306000000016869800078ae00",
                "close-too-short" to "6843020000",
                "drain" to "800078ae00",
                "flow-control-190b4d3d" to "990b4d3d0107",
                "flow-control-190b4d3f" to "990b4d3f0107",
                "flow-control-190b4d40" to "990b4d400107",
                "flow-control-190b4d41" to "990b4d410107",
                "flow-control-190b4d43" to "990b4d430107",
                "flow-control-190b4d44" to "990b4d440107",
                "huge-length-varint" to "00c0000000ffffffff",
                "unknown-type-len3" to "0003aabbcc",
            )
    }
}
