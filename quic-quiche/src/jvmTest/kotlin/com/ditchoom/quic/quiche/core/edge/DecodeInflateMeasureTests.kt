package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.decode.DecodePolicy
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * The inflate cell of [DecodeRateMeasureTests]'s table (`DECODE-RATE Transform inflate`). JVM only: java.util.zip is the one
 * inflate this build has (buffer-compression is not a dependency of the core), so no common test can measure it. The rate is a
 * byte of OUTPUT, which is what a codec's frame length is declared in.
 */
class DecodeInflateMeasureTests {
    @Test
    fun inflateIsNoSlowerThanThePolicysTransformRate() {
        var worst = 0.0
        for (size in intArrayOf(1024, 16 * 1024, 64 * 1024)) {
            val plain = ByteArray(size) { ((it * 31) xor (it ushr 3)).toByte() }
            val compressed = ByteArray(size + 64)
            val deflater = Deflater(6)
            deflater.setInput(plain)
            deflater.finish()
            val length = deflater.deflate(compressed)
            deflater.end()
            val inflater = Inflater()
            val out = ByteArray(size)
            fun once() {
                inflater.reset()
                inflater.setInput(compressed, 0, length)
                var got = 0
                while (got < size) got += inflater.inflate(out, got, size - got)
            }
            val iterations = maxOf(64, 8 * 1024 * 1024 / size)
            val warm = TimeSource.Monotonic.markNow()
            while (warm.elapsedNow().inWholeMilliseconds < 300) once()
            val rates = DoubleArray(9)
            for (round in rates.indices) {
                val from = TimeSource.Monotonic.markNow()
                repeat(iterations) { once() }
                rates[round] = from.elapsedNow().inWholeNanoseconds.toDouble() / (iterations.toDouble() * size)
            }
            rates.sort()
            println("DECODE-RATE Transform inflate size=$size ns/B=${rates[4]}")
            if (size == 64 * 1024) worst = rates[4]
            inflater.end()
        }
        assertTrue(worst * 1000 / 4.0 <= DecodePolicy.Measured.picosPerByte(DecodeCost.Transform), "inflate $worst ns/B vs the policy")
    }
}
