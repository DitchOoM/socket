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
    /**
     * The policy is not optimistic on the JVM: for each class its rate is not below a quarter of what this machine measured at 64 KiB
     * (a busy machine reads slower than an idle one; the policy's rate is the slowest platform's, so it is above the JVM's).
     */
    @Test
    fun thePolicysRatesAreNotBelowWhatTheJvmMeasures() {
        val size = 64 * 1024
        val parse = DecodeRates.parseRate(size)
        val copy = maxOf(DecodeRates.copyRate(size), DecodeRates.stringRate(size))
        val transform = DecodeRates.aesGcmRate(size)
        val policy = DecodePolicy.Measured
        assertTrue(
            parse * 1000 / 4.0 <= policy.picosPerByte(DecodeCost.Parse),
            "Parse $parse ns/B vs the policy's ${policy.picosPerByte(DecodeCost.Parse)} ps/B",
        )
        assertTrue(
            copy * 1000 / 4.0 <= policy.picosPerByte(DecodeCost.Copy),
            "Copy $copy ns/B vs the policy's ${policy.picosPerByte(DecodeCost.Copy)} ps/B",
        )
        assertTrue(
            transform * 1000 / 4.0 <= policy.picosPerByte(DecodeCost.Transform),
            "Transform $transform ns/B vs the policy's ${policy.picosPerByte(DecodeCost.Transform)} ps/B",
        )
    }

    /** Text of a 64-word vocabulary in a fixed pseudo-random order: compresses about 3 to 1, as prose and JSON do, not as a repeating pattern would. */
    private fun text(size: Int): ByteArray {
        val words = Array(64) { w -> "w${w * 7919 % 1009}x".repeat(1 + w % 3) }
        val out = java.io.ByteArrayOutputStream(size + 16)
        var state = 0x9E3779B9.toInt()
        while (out.size() < size) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            out.write(words[(state ushr 8) and 63].toByteArray())
            out.write(' '.code)
        }
        return out.toByteArray().copyOf(size)
    }

    @Test
    fun inflateIsNoSlowerThanThePolicysTransformRate() {
        var worst = 0.0
        for (size in intArrayOf(1024, 16 * 1024, 64 * 1024)) {
            val plain = text(size)
            val compressed = ByteArray(size + 64)
            println("DECODE-RATE (inflate input is text of a 64-word vocabulary)")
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
