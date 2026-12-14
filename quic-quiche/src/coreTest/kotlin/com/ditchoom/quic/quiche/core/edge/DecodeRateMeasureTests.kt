package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.Aad
import com.ditchoom.buffer.crypto.Aead
import com.ditchoom.buffer.crypto.AesGcmKey
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.aesGcm
import com.ditchoom.buffer.readString
import com.ditchoom.io.decode.DecodeCost
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * What a decode costs a byte for each [DecodeCost] class on this platform, measured. [DecodeRateMeasureTests] prints it on every
 * target that runs the core suites; the JVM suite asserts the policy is not below it. A Kotlin/Native TEST binary is a debug build
 * (about 100 times slower than the release one), so its numbers are not the policy's source: `benchmarks/native` measures the
 * release binary (`decodeParse65536` and the like, docs/perf-log.md).
 */
internal object DecodeRates {
    val SIZES = intArrayOf(64, 1024, 16 * 1024, 64 * 1024)

    fun fmt(value: Double): String = (kotlin.math.round(value * 1000) / 1000).toString()

    /** What a generated codec does: reads fields (two ints and a long) one after another and keeps them. */
    fun parseRate(size: Int): Double {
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
    fun copyRate(size: Int): Double {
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
    fun stringRate(size: Int): Double {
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
    fun aesGcmRate(size: Int): Double {
        val ops = (CryptoCapabilities.aesGcm as? Aead.Blocking)?.ops ?: error("this platform has no blocking AES-GCM in buffer-crypto")
        val keyBytes = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val aad = ByteArray(8)
        val plain = ByteArray(size) { (it * 7).toByte() }
        return AesGcmKey.of(BufferFactory.Default.wrap(keyBytes)).use { key ->
            val sealed =
                ops.sealWithNonceBlocking(
                    key,
                    BufferFactory.Default.wrap(nonce),
                    BufferFactory.Default.wrap(plain),
                    Aad.Of(BufferFactory.Default.wrap(aad)),
                )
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

    private const val ROUNDS = 9
    private const val WARM_UP_MS = 300L
    private const val BYTES_PER_ROUND = 8L * 1024 * 1024
}

/** Prints the decode rates of this platform (`DECODE-RATE class what size ns/B`): the table docs/perf-log.md quotes. */
class DecodeRateMeasureTests {
    @Test
    fun theDecodeRatesOfThisPlatformArePrinted() {
        for (size in DecodeRates.SIZES) {
            val rates =
                listOf(
                    "Parse fields" to DecodeRates.parseRate(size),
                    "Copy owned-buffer" to DecodeRates.copyRate(size),
                    "Copy utf8-string" to DecodeRates.stringRate(size),
                    "Transform aes-gcm-open" to DecodeRates.aesGcmRate(size),
                )
            for ((what, rate) in rates) {
                println("DECODE-RATE $what size=$size ns/B=${DecodeRates.fmt(rate)}")
                assertTrue(rate > 0.0, "$what at $size bytes measured $rate")
            }
        }
    }
}
