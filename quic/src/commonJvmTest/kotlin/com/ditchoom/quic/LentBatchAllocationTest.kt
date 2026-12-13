@file:OptIn(InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LentAfterScope
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The public datagram batch lends each datagram guarded, and the guard costs no allocation: a lease taken and ended around
 * each datagram, the bytes read through it, 0 B a datagram on the calling thread. The ns/op beside it is what the guard adds
 * to reading the raw buffer. `jvmAllocationC1Test` runs this with C2 off.
 */
class LentBatchAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Raw(
        private val datagrams: List<ReadBuffer>,
    ) : QuicDatagramBatch {
        override val size: Int = datagrams.size

        override fun get(index: Int): ReadBuffer = datagrams[index]
    }

    private fun batch(): Pair<Raw, Array<ReadBuffer>> {
        val datagrams =
            Array<ReadBuffer>(BATCH) {
                BufferFactory.Default.allocate(MESSAGE.bytes).also { b ->
                    repeat(MESSAGE) { b.writeByte(5) }
                    b.resetForRead()
                }
            }
        return Raw(datagrams.asList()) to datagrams
    }

    private fun rewind(buffers: Array<ReadBuffer>) {
        for (i in buffers.indices) buffers[i].position(0)
    }

    @Test
    fun aDatagramLentFromABatchIsGuardedAndAllocatesNothing() {
        val (raw, buffers) = batch()
        var sum = 0L
        val guarded = LentBatch(raw)
        repeat(WARM_UP) {
            rewind(buffers)
            guarded.forEach { sum += remaining + readByte() }
        }
        val id = Thread.currentThread().threadId()
        val rounds =
            List(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                repeat(OPS) {
                    rewind(buffers)
                    guarded.forEach { sum += remaining + readByte() }
                }
                threads.getThreadAllocatedBytes(id) - before
            }
        val plain =
            List(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                repeat(OPS) {
                    rewind(buffers)
                    for (i in buffers.indices) sum += buffers[i].remaining() + buffers[i].readByte()
                }
                threads.getThreadAllocatedBytes(id) - before
            }
        val perDatagram = (OPS * BATCH).toLong()
        println("guarded datagram batch: ${rounds.min() / perDatagram} B/op; unguarded: ${plain.min() / perDatagram} B/op")
        var guardedNs = Double.MAX_VALUE
        var plainNs = Double.MAX_VALUE
        repeat(ROUNDS) {
            var start = System.nanoTime()
            repeat(TIMED) {
                rewind(buffers)
                guarded.forEach { sum += remaining + readByte() }
            }
            guardedNs = minOf(guardedNs, (System.nanoTime() - start).toDouble() / (TIMED * BATCH))
            start = System.nanoTime()
            repeat(TIMED) {
                rewind(buffers)
                for (i in buffers.indices) sum += buffers[i].remaining() + buffers[i].readByte()
            }
            plainNs = minOf(plainNs, (System.nanoTime() - start).toDouble() / (TIMED * BATCH))
        }
        println("guarded datagram batch: $guardedNs ns/op; unguarded: $plainNs ns/op (sum $sum)")
        assertEquals(0L, rounds.min(), "bytes per round of ${OPS * BATCH} guarded datagrams: $rounds")
    }

    @Test
    fun aDatagramKeptPastItsBlockThrows() {
        val (raw, _) = batch()
        var kept: com.ditchoom.io.Lent? = null
        LentBatch(raw).at(0) { kept = this }
        assertFailsWith<LentAfterScope> { kept!!.readByte() }
    }

    private companion object {
        const val MESSAGE = 64
        const val BATCH = 8
        const val OPS = 1_000
        const val TIMED = 200_000
        const val WARM_UP = 3_000
        const val ROUNDS = 8
    }
}
