@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.sansio.ExperimentalSansIoApi
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The transport's per-message paths allocate nothing in steady state: a receive chunk lent, sliced into kept pieces
 * and returned; and writes packed into gathers by [PackingWriter] for writes their owner reuses (the pump's). Each
 * round is measured on its own and the smallest must be 0 B: a per-message allocation shows in every round, a JIT
 * compile request's one-off string resolution in one. `jvmAllocationC1Test` runs the same with C2 off, so a pass that
 * only C2's escape analysis earns is caught.
 */
@OptIn(ExperimentalSansIoApi::class)
class TransportPoolAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun minBytesPerRound(round: () -> Unit): List<Long> {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().threadId()
        return List(ROUNDS) {
            val before = threads.getThreadAllocatedBytes(id)
            round()
            threads.getThreadAllocatedBytes(id) - before
        }
    }

    @Test
    fun aChunkLentKeptAndReturnedAllocatesNothing() {
        val pool = ReceiveChunkPool(chunkSize = 4096, capacity = 4, memory = FactoryChunkMemory(BufferFactory.Default))
        val kept = LongArray(KEEPS) // raw handles: an array of the value class would box each one
        var delivered = 0L
        val perRound =
            minBytesPerRound {
                repeat(MESSAGES_PER_ROUND / KEEPS) {
                    val chunk = pool.acquire({ it }, { error("exhausted") }, { error("closed") })
                    for (k in 0 until KEEPS) kept[k] = handleOf(chunk.keep(k * 16, 16))
                    chunk.release()
                    for (k in 0 until KEEPS) {
                        val segments = byteSegmentsOf(kept[k])
                        delivered += segments.size.inWholeBytes
                        segments.close()
                    }
                }
            }
        assertEquals(0L, perRound.min(), "bytes per round of $MESSAGES_PER_ROUND kept messages: $perRound")
        pool.close()
        assertEquals(0, pool.alive)
        check(delivered > 0)
    }

    private class Reused(
        size: Int,
    ) : PendingWrite() {
        override val buffer: PlatformBuffer = BufferFactory.Default.allocate(size.bytes)
        var done = 0

        override fun written() {
            done++
        }

        override fun failed(cause: Throwable) = throw cause
    }

    /** Takes each gather whole when the test says so. */
    private class HeldSink : GatherSink {
        lateinit var writer: PackingWriter
        private var first: PendingWrite? = null
        private var count = 0
        var gathers = 0

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            this.first = first
            this.count = count
            gathers++
        }

        override fun takenCancelled() = error("nobody cancels here")

        fun completeAll() {
            while (true) {
                var w = first ?: return
                first = null
                var bytes = 0L
                for (i in 0 until count) {
                    bytes += w.unsent
                    if (i + 1 < count) w = w.nextInBatch!!
                }
                writer.gatherDone(bytes)
            }
        }
    }

    @Test
    fun writesPackedIntoGathersAllocateNothing() {
        val sink = HeldSink()
        val writer = PackingWriter(sink) { _, _ -> error("no suspended callers here") }.also { sink.writer = it }
        val writes = Array(BURST) { Reused(16) }
        val perRound =
            minBytesPerRound {
                repeat(MESSAGES_PER_ROUND / BURST) {
                    for (w in writes) {
                        w.buffer.position(0)
                        w.buffer.setLimit(16)
                        w.arm()
                        writer.submit(w) // the first goes out at once; the rest queue behind it
                    }
                    sink.completeAll() // ...and leave in one gather
                }
            }
        assertEquals(0L, perRound.min(), "bytes per round of $MESSAGES_PER_ROUND packed writes: $perRound")
        assertEquals(writes.sumOf { it.done }.toLong(), (WARM_UP + ROUNDS).toLong() * MESSAGES_PER_ROUND)
        // Two gathers per burst: the lone first write, then everything queued behind it.
        assertEquals((WARM_UP + ROUNDS).toLong() * (MESSAGES_PER_ROUND / BURST) * 2, sink.gathers.toLong())
    }

    /** Takes each gather whole, at once, from inside [gather]: a socket whose send buffer always has room. */
    private class TakesAtOnceSink : GatherSink {
        lateinit var writer: PackingWriter
        var gathers = 0

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            gathers++
            var w = first
            var bytes = 0L
            for (i in 0 until count) {
                bytes += w.unsent
                if (i + 1 < count) w = w.nextInBatch!!
            }
            writer.gatherDone(bytes)
        }

        override fun takenCancelled() = error("nobody cancels here")
    }

    @Test
    fun aGroupWrittenOnAFreeLinkAllocatesNothing() {
        val sink = TakesAtOnceSink()
        val writer = PackingWriter(sink) { _, _ -> error("no suspended callers here") }.also { sink.writer = it }
        val header = BufferFactory.Default.allocate(64.bytes)
        val body = BufferFactory.Default.allocate(1024.bytes)
        val group = listOf<com.ditchoom.buffer.ReadBuffer>(header, body)
        var answered = 0
        val perRound =
            minBytesPerRound {
                repeat(MESSAGES_PER_ROUND) {
                    header.position(0)
                    header.setLimit(64)
                    body.position(0)
                    body.setLimit(1024)
                    if (writer.writeGroupNow(group) === Unit) answered++
                }
            }
        assertEquals(0L, perRound.min(), "bytes per round of $MESSAGES_PER_ROUND two-buffer groups: $perRound")
        assertEquals((WARM_UP + ROUNDS).toLong() * MESSAGES_PER_ROUND, answered.toLong())
        assertEquals(answered, sink.gathers, "one gather per group")
    }

    private companion object {
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val MESSAGES_PER_ROUND = 8_192
        const val KEEPS = 8
        const val BURST = 64
    }
}
