package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The deflater and inflater of every platform agree, whole and cut anywhere, at every size that crosses a buffer edge. */
class WsDeflateRoundTripTest {
    private val sizes = listOf(1, 100, 16 * 1024, 70_000, 200_000, 2 * 1024 * 1024)

    private fun compressible(n: Int) = ByteArray(n) { (it % 7).toByte() }

    private fun random(n: Int) = Random(n).nextBytes(n)

    private fun deflate(
        data: ByteArray,
        level: Int = 6,
        windowBits: Int = 15,
    ): ByteArray {
        val z = context(BufferFactory.managed()) { newDeflater(level, windowBits) }
        val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
        check(z.deflate(data.buffer(), out, flush = true))
        z.close()
        return ByteArray(out.writeAt) { out.buffer[it] }
    }

    /** Inflates [pieces] in order through one inflater, the last one carrying the stripped tail. */
    private fun inflate(pieces: List<ByteArray>): ByteArray {
        val inflater = context(BufferFactory.managed()) { newInflater() }
        val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
        pieces.forEach { assertEquals(WsInflater.INFLATED, inflater.inflate(it.buffer(), out)) }
        inflater.close()
        return ByteArray(out.writeAt) { out.buffer[it] }
    }

    @Test
    fun everySizeRoundTripsWhole() {
        for (n in sizes) {
            for (data in listOf(compressible(n), random(n))) {
                assertContentEquals(data, inflate(listOf(deflate(data))), "size $n")
            }
        }
    }

    @Test
    fun aMessageCutAtAnyPointInflatesToTheSameBytes() {
        for (n in listOf(1, 100, 16 * 1024)) {
            for (data in listOf(compressible(n), random(n))) {
                val z = deflate(data)
                for (cut in 0..z.size) {
                    assertContentEquals(data, inflate(listOf(z.copyOf(cut), z.copyOfRange(cut, z.size))), "size $n cut $cut")
                }
            }
        }
        for (n in listOf(70_000, 200_000, 2 * 1024 * 1024)) {
            for (data in listOf(compressible(n), random(n))) {
                val z = deflate(data)
                val cuts = (0..64).map { it * z.size / 64 } + listOf(1, 2, z.size - 1)
                for (cut in cuts.distinct()) {
                    assertContentEquals(data, inflate(listOf(z.copyOf(cut), z.copyOfRange(cut, z.size))), "size $n cut $cut")
                }
            }
        }
    }

    @Test
    fun everyWindowAndLevelRoundTrips() {
        val data = compressible(200_000)
        for (level in listOf(1, 6, 9)) {
            for (bits in 9..15) {
                assertContentEquals(data, inflate(listOf(deflate(data, level, bits))), "level $level window $bits")
            }
        }
    }

    /** Raw deflate of 200,000 bytes of `i % 7`, sync-flushed, recorded from the JVM's zlib. */
    @Test
    fun aJvmMadeStreamInflatesOnEveryPlatform() {
        assertContentEquals(compressible(200_000), inflate(listOf(JVM_MADE)))
    }

    private companion object {
        val JVM_MADE: ByteArray =
            (
                "ecc541010040040030dcd13fb20a026c9f45d6fb3d214992244992244992244992244992244992244992244992244992" +
                    "244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
                    "244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
                    "244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
                    "244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
                    "244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
                    "244992244992244992244992244992244992244992244992ee2d000000ffff"
            ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
