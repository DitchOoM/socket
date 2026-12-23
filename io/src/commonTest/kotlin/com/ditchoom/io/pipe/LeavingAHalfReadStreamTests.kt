@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A reader that leaves a stream gives back all it was lent: the pieces it never took, and the one it read a part of. */
class LeavingAHalfReadStreamTests {
    private val runs =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 1024.bytes, factory = BufferFactory.Default)
    private val chunks = ReceiveChunkPool(1024, 2, FactoryChunkMemory(runs)) { }
    private val pipe = TunnelPipe(runs, MonotonicClock, 1024)

    private val stream =
        object : ByteIn {
            override val readPolicy: Deadline get() = Deadline.UntilClosed
            override val scopedReads: ScopedReads get() = pipe.reads
        }

    private fun out(): Long = runs.stats().let { it.poolMisses - it.currentPoolSize }

    private fun arrive(text: String) {
        val chunk = chunks.acquire({ it }, { null }, { null })!!
        chunk.buffer.writeText(text)
        pipe.deliver(chunk.keep(0, text.length))
        chunk.release()
    }

    @Test
    fun aPieceReadInPartGoesBackWhenItsReaderLeaves() =
        runTest {
            arrive("abcdef")
            assertEquals('a'.code.toByte(), stream.read { readByte() }.fold({ it }, { error("$it") }))
            pipe.release()
            chunks.close()
            assertEquals(0L, out())
        }

    @Test
    fun aStreamReleasedInsideAReadersBlockGivesThePieceBackWhenTheBlockEnds() =
        runTest {
            arrive("abcdef")
            stream
                .read {
                    pipe.release()
                    // Still lent: the stream is over, the block is not.
                    assertEquals("abc", readString(3))
                }.let { }
            chunks.close()
            assertEquals(0L, out())
        }

    @Test
    fun aPieceOfTwoRunsLeftBetweenThemGoesBack() =
        runTest {
            val chain = ChainedWriteBuffer(runs)
            repeat(2000) { chain.writeByte(it.toByte()) }
            val piece = byteSegmentsOf(chain.sealHandle())
            var count = 0
            piece.forEachRun { count++ }
            assertTrue(count > 1, "the piece must be of several runs, was $count")
            pipe.deliver(piece)
            stream.read { skip() }.let { }
            pipe.release()
            chunks.close()
            assertEquals(0L, out())
        }

    @Test
    fun aStreamThatWasLeftStillSaysHowItEnded() =
        runTest {
            arrive("abcdef")
            stream.read { readByte() }.let { }
            pipe.readsEnded(End.PeerFinished)
            pipe.release()
            assertEquals(End.PeerFinished, stream.read { readByte() }.fold({ error("read $it") }, { it }))
        }
}
