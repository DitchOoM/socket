package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.crypto.Aad
import com.ditchoom.buffer.crypto.Aead
import com.ditchoom.buffer.crypto.AesGcmKey
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.aesGcm
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.decode.DecodePolicy
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Measures what a decode costs a byte for each [DecodeCost] class on this platform, and prints one line a cell
 * (`DECODE-RATE class what size ns/B`), the source of [DecodePolicy.Measured]'s rates (docs/perf-log.md). It runs on every
 * target that runs the core suites (JVM, Kotlin/Native); the inflate cell is the JVM's own (DecodeInflateMeasureTests), because
 * no common inflate exists in a dependency of this module.
 *
 * What it asserts is that the policy is not optimistic: the rate [DecodePolicy.Measured] uses for a class is not below what was
 * measured here at the size that matters (64 KiB), within a factor of [SLACK] for a machine that is busy. A policy that
 * placed a message on the loop on a rate faster than the hardware does would hold the loop past its turn.
 */
class DecodeRateMeasureTests {
    @Test
    fun theMeasuredRatesAreWhatThePolicyAssumes() {
        val parse = parseRate(SIZES.last())
        val copy = maxOf(copyRate(SIZES.last()), stringRate(SIZES.last()))
        val transform = aesGcmRate(SIZES.last())
        for (size in SIZES) {
            println("DECODE-RATE Parse fields size=$size ns/B=${fmt(parseRate(size))}")
            println("DECODE-RATE Copy owned-buffer size=$size ns/B=${fmt(copyRate(size))}")
            println("DECODE-RATE Copy utf8-string size=$size ns/B=${fmt(stringRate(size))}")
            println("DECODE-RATE Transform aes-gcm-open size=$size ns/B=${fmt(aesGcmRate(size))}")
        }
        val policy = DecodePolicy.Measured
        assertTrue(parse * 1000 / SLACK <= policy.picosPerByte(DecodeCost.Parse), "Parse $parse ns/B vs the policy's ${policy.picosPerByte(DecodeCost.Parse)} ps/B")
        assertTrue(copy * 1000 / SLACK <= policy.picosPerByte(DecodeCost.Copy), "Copy $copy ns/B vs the policy's ${policy.picosPerByte(DecodeCost.Copy)} ps/B")
        assertTrue(transform * 1000 / SLACK <= policy.picosPerByte(DecodeCost.Transform), "Transform $transform ns/B vs the policy's ${policy.picosPerByte(DecodeCost.Transform)} ps/B")
    }

    private fun fmt(value: Double): String = (kotlin.math.round(value * 1000) / 1000).toString()

    /** What a generated codec does: reads fields (two ints and a long) one after another and keeps them. */
    private fun parseRate(size: Int): Double {
        val source = BufferFactory.Default.allocate(size.bytes)
        repeat(size / 4) { source.writeInt(it * 31) }
        source.resetForRead()
        var sink = 0L
        return nanosPerByte(size) {
            source.position(0)
            var left = size
            while (left >= 16) {
                sink += source.readInt()
                sink += source.readInt()
                sink += source.readLong()
                left -= 16
            }
        }.also { if (sink == 42L) println() }
    }

    /** What a codec does that keeps its payload: moves it into memory of its own. */
    private fun copyRate(size: Int): Double {
        val source = BufferFactory.Default.allocate(size.bytes)
        repeat(size / 4) { source.writeInt(it * 31) }
        source.resetForRead()
        var kept: ReadBuffer? = null
        return nanosPerByte(size) {
            source.position(0)
            val own = BufferFactory.Default.allocate(size.bytes)
            own.write(source)
            own.resetForRead()
            kept = own
        }.also { if (kept == null) println() }
    }

    /** A payload decoded to a string. */
    private fun stringRate(size: Int): Double {
        val source = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { source.writeByte(('a'.code + it % 26).toByte()) }
        source.resetForRead()
        var length = 0
        return nanosPerByte(size) {
            source.position(0)
            length += source.readString(size).length
        }.also { if (length == -1) println() }
    }

    /** What a decoder that decrypts does: AES-GCM open of [size] bytes of ciphertext, tag included. */
    private fun aesGcmRate(size: Int): Double {
        val ops = (CryptoCapabilities.aesGcm as? Aead.Blocking)?.ops ?: error("this platform has no blocking AES-GCM in buffer-crypto")
        val keyBytes = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = ByteArray(8)
        val plain = ByteArray(size) { (it * 7).toByte() }
        return AesGcmKey.of(BufferFactory.Default.wrap(keyBytes)).use { key ->
            val sealed = ops.sealWithNonceBlocking(key, BufferFactory.Default.wrap(nonce), BufferFactory.Default.wrap(plain), Aad.Of(BufferFactory.Default.wrap(aad)))
            val cipher = sealed.readByteArray(sealed.remaining())
            var opened = 0
            nanosPerByte(size) {
                opened +=
                    ops
                        .openWithNonceBlocking(
                            BufferFactory.Default.wrap(nonce),
                            BufferFactory.Default.wrap(cipher),
                            key,
                            Aad.Of(BufferFactory.Default.wrap(aad)),
                        ).remaining()
            }.also { if (opened == -1) println() }
        }
    }

    /** The median over [ROUNDS] rounds of the nanoseconds a byte [work] takes, after a warm-up. */
    private fun nanosPerByte(
        size: Int,
        work: () -> Unit,
    ): Double {
        val iterations = maxOf(64, (BYTES_PER_ROUND / size).toInt())
        val warm = TimeSource.Monotonic.markNow()
        while (warm.elapsedNow().inWholeMilliseconds < WARM_UP_MS) work()
        val rates = DoubleArray(ROUNDS)
        for (round in 0 until ROUNDS) {
            val started = TimeSource.Monotonic.markNow()
            repeat(iterations) { work() }
            rates[round] = started.elapsedNow().inWholeNanoseconds.toDouble() / (iterations.toDouble() * size)
        }
        rates.sort()
        return rates[ROUNDS / 2]
    }

    private companion object {
        val SIZES = intArrayOf(64, 1024, 16 * 1024, 64 * 1024)
        const val ROUNDS = 9
        const val WARM_UP_MS = 300L
        const val BYTES_PER_ROUND = 8L * 1024 * 1024

        /** A busy machine reads slower than an idle one; the policy is not wrong for a factor of this. */
        const val SLACK = 4.0
    }
}
