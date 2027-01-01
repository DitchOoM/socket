@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
    InternalIoApi::class,
    InternalBufferApi::class,
    ExperimentalCoroutinesApi::class,
)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.KeptBytes
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.ChunkMemory
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.ReceiveChunk
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.io.read
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A reader that keeps pieces past its read, on a link of [CAPACITY] read buffers: what is kept is the reader's, and the link has as many to
 * read into as if nobody kept any. Half as many are kept as they came; after that the reader has copies.
 */
class KeptPastItsReadTests {
    private var woken = 0
    private val memory = FactoryChunkMemory(BufferFactory.Default)
    private var copies = 0

    private val copying =
        object : BufferFactory by BufferFactory.Default {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ) = BufferFactory.Default.allocate(size, byteOrder).also { copies++ }
        }
    private val pool = ReceiveChunkPool(CHUNK, CAPACITY, memory) { woken++ }
    private val inbox = PieceInbox(VirtualClock())
    private val link =
        object : ByteIn {
            override val readPolicy: Deadline = Deadline.UntilClosed
            override val scopedReads: ScopedReads = ChunkedReads(PieceSource(inbox), memory = copying, clock = VirtualClock())
        }
    private var arrived = 0

    private fun lent(): ReceiveChunk? = pool.acquire({ it }, { null }, { null })

    /** A read buffer full of the next octets arrives, as one piece for the reader; false when the link has none to read into. */
    private fun arrives(): Boolean {
        val chunk = lent() ?: return false
        repeat(CHUNK) { chunk.buffer.writeByte((arrived++ / 3).toByte()) }
        inbox.deliver(chunk.keepUnread(0, CHUNK))
        chunk.release()
        return true
    }

    private suspend fun keepsOne(): ByteSegments = link.read { retain() }.fold({ it }, { error("$it") })

    private fun assertWhole(kept: KeptBytes) {
        var at = 0
        kept.forEachRun { run -> for (i in run.position() until run.limit()) assertEquals((at++ / 3).toByte(), run[i]) }
        assertEquals(arrived, at)
    }

    @Test
    fun theLinkHasItsReadBuffersWhateverIsKept() =
        runTest {
            val kept = ArrayList<ByteSegments>()
            repeat(5 * CAPACITY) {
                assertTrue(arrives(), "a read buffer for piece $it")
                kept += keepsOne()
            }
            assertEquals(CAPACITY / 2, pool.lentNow, "so many are kept as they came")
            assertEquals(5 * CAPACITY - CAPACITY / 2, copies)
            // All of its own bound for what nobody has read.
            repeat(CAPACITY) { assertTrue(arrives()) }
            assertFalse(pool.canLend())
            assertNull(lent())
            for (piece in kept) piece.close()
            assertNull(lent(), "what was kept is no part of the bound, held or not")
            inbox.leave()
            assertTrue(pool.allHome)
            pool.close()
            assertEquals(0, pool.alive)
        }

    @Test
    fun aPieceKeptGivesALinkWithoutABufferOneToReadInto() =
        runTest {
            while (arrives()) Unit
            woken = 0
            val kept = keepsOne()
            assertEquals(1, woken)
            assertTrue(arrives())
            kept.close()
            inbox.leave()
            pool.close()
        }

    @Test
    fun onceSomeAreClosedOthersAreKeptAsTheyCame() =
        runTest {
            val kept = List(CAPACITY / 2 + 1) { keptOne() }
            assertEquals(1, copies)
            kept.first().close()
            val next = keptOne()
            assertEquals(1, copies)
            next.close()
            for (piece in kept.drop(1)) piece.close()
            assertTrue(pool.allHome)
            pool.close()
        }

    private suspend fun keptOne(): ByteSegments {
        assertTrue(arrives())
        return keepsOne()
    }

    /** What a reader waits for may need the very buffer it holds, whether it waits for so many bytes or for the end of a message. */
    @Test
    fun aReaderThatWaitsForTheRestHoldsNoReadBuffer() =
        runTest {
            val waits: List<suspend () -> Outcome<Int, Failure>> =
                listOf(
                    { link.read(atLeast = 2 * CHUNK) { remaining.also { skip() } } },
                    { link.read(OfTwoReads) { it } },
                )
            for (wait in waits) {
                assertTrue(arrives())
                val reading = async { wait() }
                runCurrent()
                assertTrue(pool.allHome)
                assertTrue(arrives())
                assertEquals(2 * CHUNK, reading.await().fold({ it }, { error("$it") }))
                assertTrue(pool.allHome)
            }
            pool.close()
        }

    /** A message of two read buffers. */
    private object OfTwoReads : Decoder<Int>, FrameDetector {
        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize = if (stream.available() == baseOffset) FrameSize.NeedsMoreData else FrameSize.declared(1, 2L * CHUNK - 1)

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.remaining().also { buffer.position(buffer.limit()) }
    }

    /** A factory that cannot give a buffer once: the link has all of its buffers after that, and no ask goes on for ever. */
    @Test
    fun aBufferThatCouldNotBeMadeIsNoneLess() {
        var fails = true
        val sometimes =
            object : ChunkMemory {
                override fun allocate(size: Int): PlatformBuffer = if (fails) throw NoMemory() else memory.allocate(size)

                override fun free(buffer: PlatformBuffer) = memory.free(buffer)
            }
        val pool = ReceiveChunkPool(CHUNK, CAPACITY, sometimes)
        assertFailsWith<NoMemory> { pool.canLendOne() }
        fails = false
        repeat(CAPACITY) { assertTrue(pool.canLendOne()) }
        assertFalse(pool.canLendOne())
        assertEquals(CAPACITY, pool.resident)
    }

    private class NoMemory : Exception()

    private fun ReceiveChunkPool.canLendOne(): Boolean = acquire({ true }, { false }, { false })

    /** Two flows' pieces in one read buffer: kept by both it is one, whoever keeps last. */
    @Test
    fun aReadBufferThatTwoKeepIsOne() {
        val chunk = assertNotNull(lent())
        val pieces = List(2) { chunk.keepUnread(it, 1) }
        chunk.release()
        repeat(3) { assertTrue(pool.takeOver(chunk)) }
        assertEquals(1, pool.lentNow)
        repeat(CAPACITY) { assertNotNull(lent()) }
        assertNull(lent())
        pieces[0].close()
        assertEquals(CAPACITY + 1, pool.lentNow)
        pieces[1].close()
        assertEquals(CAPACITY, pool.lentNow)
    }

    @Test
    fun aBodyOfHalfTheLinksMemoryIsKeptWithNoCopyAndALargerOneWithOneOfTheRest() =
        runTest {
            repeat(CAPACITY / 2) { arrives() }
            inbox.ended(End.PeerFinished)
            link.retainAll(1.MiB).fold({ it }, { error("$it") }).use(::assertWhole)
            assertEquals(0, copies)
            assertTrue(pool.allHome)
            pool.close()
        }

    /** What came is kept in as few buffers as its size asks for: it is not one for each piece. */
    @Test
    fun whatIsCopiedOfALongBodyIsJoined() =
        runTest {
            repeat(CAPACITY / 2) { assertTrue(pool.takeOver(assertNotNull(lent()))) }
            // As the lane delivers while the reader reads: each turn a piece is there before it is asked for.
            val source =
                object : ByteIn {
                    private val pieces = PieceSource(inbox)
                    override val readPolicy: Deadline = Deadline.UntilClosed
                    override val scopedReads: ScopedReads =
                        ChunkedReads(
                            object : ChunkReads by pieces {
                                override fun now(): Any {
                                    if (arrived < MANY * CHUNK) arrives() else inbox.ended(End.PeerFinished)
                                    return pieces.now()
                                }
                            },
                            memory = copying,
                            clock = VirtualClock(),
                        )
                }
            source.retainAll(4.MiB).fold({ it }, { error("$it") }).use(::assertWhole)
            assertTrue(copies <= 32 + 4 + MANY * CHUNK / 65_536, "$copies buffers for ${MANY * CHUNK} octets in $MANY pieces")
        }

    /** The library's own memory comes in runs of 64 KiB, however few bytes are asked for. */
    @Test
    fun smallCopiesShareTheBufferTheyLieIn() =
        runTest {
            val runs = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 65_536.bytes)

            fun out(): Long = runs.stats().let { it.poolMisses - it.currentPoolSize }
            val reads = ChunkedReads(PieceSource(inbox), memory = runs, clock = VirtualClock())
            val small =
                object : ByteIn {
                    override val readPolicy: Deadline = Deadline.UntilClosed
                    override val scopedReads: ScopedReads = reads
                }
            repeat(CAPACITY / 2) { assertTrue(pool.takeOver(assertNotNull(lent()))) }
            val kept =
                List(50) {
                    assertTrue(arrives())
                    small.read { retain() }.fold({ it }, { error("$it") })
                }
            assertEquals(2L, out(), "${50 * CHUNK} bytes in runs of 64 KiB")
            assertWhole(KeptBytes(kept))
            for (piece in kept.drop(1)) piece.close()
            assertEquals(1L, out())
            kept.first().close()
            assertEquals(0L, out())
            runs.trim(ByteCount.ZERO)
        }

    private companion object {
        const val CHUNK = 2048
        const val CAPACITY = 8
        const val MANY = 200
    }
}
