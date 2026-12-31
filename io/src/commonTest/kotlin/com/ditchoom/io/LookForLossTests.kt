@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.TransferFailed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration

/** The half-close's look at the link ([ChunkedReads.lookForLoss]): what it finds is kept for the reads, and it never takes a reader's turn. */
class LookForLossTests {
    private class Source(
        private val answers: ArrayDeque<Any>,
    ) : ChunkReads {
        var calls = 0

        override fun now(): Any {
            calls++
            return answers.removeFirstOrNull() ?: NotNow
        }

        override suspend fun next(deadline: Duration): Any = NotNow
    }

    private class Reads(
        source: ChunkReads,
    ) : ChunkedReads(source, clock = MonotonicClock) {
        override fun failureOf(thrown: Throwable): TransferFailed? = if (thrown is Reset) LinkFailures.peerReset else null
    }

    private class Reset : RuntimeException()

    private fun chunk(vararg bytes: Int): ReadBuffer =
        BufferFactory.managed().allocate(bytes.size.bytes).also { buffer ->
            bytes.forEach { buffer.writeByte(it.toByte()) }
            buffer.resetForRead()
        }

    @Test
    fun bytesTheLookFindsReachTheNextReadInOrder() {
        val source = Source(ArrayDeque(listOf(chunk(1, 2), chunk(3))))
        val reads = Reads(source)
        assertEquals(LinkLoss.NotSeen, reads.lookForLoss())
        // The look took the first chunk; the read gets it first, then the one it asks the source for.
        val got = reads.takeNow(3)
        assertEquals(reads, got)
        reads.readDone()
    }

    @Test
    fun aResetTheLookFindsIsSeenAndEndsTheNextRead() {
        val reads = Reads(Source(ArrayDeque(listOf(Reset()))))
        assertIs<LinkLoss.Seen>(reads.lookForLoss())
        assertIs<LinkLoss.Seen>(reads.lossSeen())
    }

    @Test
    fun aLookWhileAReadHasTheTurnDoesNotTouchTheSourceAndDoesNotFail() {
        val source = Source(ArrayDeque())
        val reads = Reads(source)
        // A read that found nothing now keeps the turn while it waits.
        assertEquals(NotNow, reads.takeNow(1))
        val before = source.calls
        assertEquals(LinkLoss.NotSeen, reads.lookForLoss())
        assertEquals(before, source.calls, "the look left the link to the reader")
    }
}
