@file:OptIn(InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.End
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * Keeping a multi-piece body costs the pieces' handles and nothing that grows with their bytes: the bytes allocated to keep and
 * close [PIECES] pieces differ by under 512 B between pieces of 1 KiB and of 256 KiB (no copy, so nothing is sized by a piece), and
 * stay under 128 B a piece (about 55 B with C2, about 100 B with C1). `jvmAllocationC1Test` runs this class again with C2 off,
 * where nothing is scalar-replaced.
 */
class KeepAllAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** [count] buffers of [size] bytes, each handed out once per [rewind], then the end; their memory is never freed, so a round reuses it. */
    private class Body(
        size: Int,
        count: Int,
    ) : ChunkReads {
        private val pieces =
            List(count) {
                val buffer = BufferFactory.Default.allocate(size.bytes)
                repeat(size) { at -> buffer.writeByte(at.toByte()) }
                buffer.resetForRead()
                buffer
            }
        private var next = 0

        private companion object {
            val KEEP = RunRelease { }
        }

        fun rewind() {
            next = 0
            for (piece in pieces) {
                piece.setLimit(piece.capacity)
                piece.position(0)
            }
        }

        override suspend fun next(deadline: Duration): Any = if (next < pieces.size) pieces[next++] else End.PeerFinished

        override fun handOver(bytes: ReadBuffer): ByteSegments? = byteSegmentsOfRun(bytes, KEEP)

        override fun giveBack(bytes: ReadBuffer) = Unit
    }

    private fun link(body: Body): ByteIn {
        val reads = ChunkedReads(body)
        return object : ByteIn {
            override val readPolicy: Deadline = Deadline.UntilClosed

            override val scopedReads: ScopedReads = reads
        }
    }

    /** The least bytes the calling thread allocates keeping and closing a [PIECES]-piece body of pieces of [size]. */
    private fun keptBytes(size: Int): Long {
        val id = Thread.currentThread().threadId()
        val body = Body(size, PIECES)
        val links = List(WARM_UP + ROUNDS) { link(body) }
        var least = Long.MAX_VALUE
        runBlocking {
            for ((round, link) in links.withIndex()) {
                body.rewind()
                val before = threads.getThreadAllocatedBytes(id)
                val kept = link.retainAll(64.MiB).fold({ it }, { error("$it") })
                kept.close()
                val spent = threads.getThreadAllocatedBytes(id) - before
                if (round >= WARM_UP) least = minOf(least, spent)
            }
        }
        return least
    }

    @Test
    fun keepingAMultiPieceBodyAllocatesNothingSizedByItsBytes() {
        val small = keptBytes(1024)
        val large = keptBytes(256 * 1024)
        println("KeepAllAllocationTest: $PIECES pieces: 1 KiB pieces $small B, 256 KiB pieces $large B per body")
        assertTrue(large <= small + SIZE_SLACK, "256 times the bytes per piece cost ${large - small} B more: $small B -> $large B")
        assertTrue(large <= MOST_PER_PIECE * PIECES, "keeping $PIECES pieces took $large B, over $MOST_PER_PIECE B a piece")
    }

    private companion object {
        const val PIECES = 16
        const val WARM_UP = 3_000
        const val ROUNDS = 500
        const val MOST_PER_PIECE = 128L

        /** A piece's size may change a slice or two, never the bytes: 256 times the bytes costs well under 1 KiB more. */
        const val SIZE_SLACK = 512L
    }
}
