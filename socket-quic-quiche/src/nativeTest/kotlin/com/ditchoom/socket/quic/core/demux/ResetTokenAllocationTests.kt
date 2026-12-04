@file:OptIn(NativeRuntimeApi::class, ExperimentalStdlibApi::class)

package com.ditchoom.socket.quic.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.quic.SystemEntropy
import com.ditchoom.socket.quic.core.testing.nativeBytes
import kotlin.native.runtime.GC
import kotlin.native.runtime.GCInfo
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration

/**
 * A server's loop derives a stateless reset token for every id it issues, eight a connection. On Kotlin/Native a
 * derivation that allocates hands the loop to the collector: CI run 47374974260's server loop spent seconds a pass
 * deriving tokens and parked in the collector's mutator assists while 22 of 64 handshakes waited past their deadline.
 * Counted exactly as [com.ditchoom.socket.quic.core.edge.platformAllocationGate] counts: the objects a collection's sweep
 * found, less those the one before kept, with the collector held off between them; debug binary included, since that is
 * the binary the tests run.
 */
class ResetTokenAllocationTests {
    @Test
    fun aTokenIsDerivedWithoutAllocatingOnTheKotlinHeap() {
        val tokens = ResetTokens(BufferFactory.Default, ResetKey.Shared.drawn(), SystemEntropy.shared)
        val out = nativeBytes(ResetTokens.TOKEN_BYTES)
        val interval = GC.regularGCInterval
        val least = GC.minHeapBytes
        try {
            repeat(DERIVATIONS) { tokens.write(it.toLong(), it.toLong() xor SALT, out, 0) }
            GC.regularGCInterval = Duration.INFINITE
            GC.minHeapBytes = HELD_OFF
            GC.collect()
            val perToken = ArrayList<Double>()
            var interrupted = 0
            while (perToken.size < ROUNDS) {
                if (interrupted > ROUNDS) fail("every window was interrupted by another collection")
                GC.collect()
                val start = last()
                repeat(DERIVATIONS) { tokens.write(it.toLong(), it.toLong() xor SALT, out, 0) }
                GC.collect()
                val end = last()
                if (end.epoch != start.epoch + 1) {
                    interrupted++
                    continue
                }
                perToken += (found(end) - kept(start)).toDouble() / DERIVATIONS
            }
            val fewest = perToken.min()
            assertTrue(fewest <= IDLE_FLOOR, "a derivation allocated $fewest objects (rounds: $perToken)")
        } finally {
            GC.minHeapBytes = least
            GC.regularGCInterval = interval
            out.free()
            tokens.free()
        }
    }

    private fun last(): GCInfo = GC.lastGCInfo ?: fail("the collector reported no collection")

    private fun found(info: GCInfo): Long = info.sweepStatistics.values.sumOf { it.sweptCount + it.keptCount }

    private fun kept(info: GCInfo): Long = info.sweepStatistics.values.sumOf { it.keptCount }

    private companion object {
        const val DERIVATIONS = 2_000
        const val ROUNDS = 5
        const val SALT = 0x5A5A5A5A5A5A5A5AL
        const val HELD_OFF = 2L shl 30

        /** The process's idle threads' share of a window, below one object a derivation. */
        const val IDLE_FLOOR = 0.05
    }
}
