@file:OptIn(InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.PartAlreadyRead
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * Keeping a whole body: [retainAll] holds the pieces a link delivered with no copy of ours when the link lets its buffers
 * go, [KeptBytes.contiguous] is the one copy, [readAll] lends the same pieces for a block, and the limit stops growth.
 * Copies are counted two ways: the memory a kept piece reads is the memory the source delivered (a write to the source's
 * buffer after the keep shows through), and the factories the link and the join draw from are asked for nothing, and for
 * one buffer, respectively.
 */
class KeptBytesTests {
    /** Hands out [pieces] one by one, then [ending]; [hands] says whether its buffers can leave it. */
    private class Pieces(
        private val pieces: ArrayDeque<ReadBuffer>,
        private val hands: Boolean = true,
        private val ending: End = End.PeerFinished,
    ) : ChunkReads {
        override suspend fun next(deadline: Duration): Any = pieces.removeFirstOrNull() ?: ending

        /** What was given back is another's to write, and goes back to its memory: a kept byte that was no copy would show it. */
        override fun giveBack(bytes: ReadBuffer) {
            (bytes as PlatformBuffer).run { for (i in 0 until limit()) set(i, 99.toByte()) }
            bytes.freeIfNeeded()
        }

        override fun handOver(bytes: ReadBuffer): ByteSegments? = if (hands) super.handOver(bytes) else null
    }

    /** Counts what it is asked for. */
    private class CountingFactory : BufferFactory {
        var buffers = 0
        var bytesAsked = 0L

        override val allocatesNativeMemory: Boolean get() = BufferFactory.Default.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            buffers++
            bytesAsked += size.inWholeBytes
            return BufferFactory.Default.allocate(size, byteOrder)
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)
    }

    private fun piece(
        size: Int,
        first: Int,
    ): PlatformBuffer {
        val buffer = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { buffer.writeByte((first + it).toByte()) }
        buffer.resetForRead()
        return buffer
    }

    private fun link(
        source: ChunkReads,
        memory: BufferFactory = BufferFactory.Default,
    ): ByteIn {
        val reads = ChunkedReads(source, memory = memory, clock = MonotonicClock)
        return object : ByteIn {
            override val readPolicy: Deadline = Deadline.UntilClosed

            @InternalIoApi
            override val scopedReads: ScopedReads = reads
        }
    }

    private fun KeptBytes.bytesRead(): List<Int> {
        val out = ArrayList<Int>()
        forEachRun { run -> for (i in run.position() until run.limit()) out += run[i].toInt() }
        return out
    }

    @Test
    fun aLinkThatLetsItsBuffersGoIsKeptWithNoCopy() =
        runTest {
            val first = piece(4, 10)
            val second = piece(3, 50)
            val third = piece(5, 100)
            val memory = CountingFactory()
            val open = openSegmentCount()
            val kept = link(Pieces(ArrayDeque(listOf(first, second, third))), memory).retainAll(1024.bytes).fold({ it }, { error("$it") })
            assertEquals(12L, kept.size.inWholeBytes)
            assertEquals(0, memory.buffers, "keeping drew nothing from the link's factory: no copy")
            // The kept memory is the memory that arrived: a write to the source's buffer shows through.
            first.set(0, 99.toByte())
            third.set(2, 77.toByte())
            val seen = kept.bytesRead()
            assertEquals(99, seen[0])
            assertEquals(77, seen[9])
            assertEquals(listOf(11, 12, 13), seen.subList(1, 4))
            kept.close()
            assertEquals(open, openSegmentCount(), "closing gave every piece back")
        }

    /** A read of everything that ended early let go of what it held: the rest is never answered as everything. */
    @Test
    fun everythingAskedAgainAfterAPartWasLetGoIsRefused() =
        runTest {
            val idles =
                object : ChunkReads {
                    private var asked = 0

                    override suspend fun next(deadline: Duration): Any =
                        when (++asked) {
                            1 -> piece(4, 10)
                            2 -> DeadlinePassed(0)
                            3 -> piece(3, 50)
                            else -> End.PeerFinished
                        }

                    override fun giveBack(bytes: ReadBuffer) = Unit
                }
            val slow = link(idles)
            assertIs<End.Lost>(slow.retainAll(1024.bytes).fold({ error("kept a part") }, { it }))
            assertSame(PartAlreadyRead, slow.retainAll(1024.bytes).fold({ error("the rest was told as everything") }, { it }))
            assertEquals(3, slow.read { remaining.also { skip() } }.fold({ it }, { error("$it") }), "a read piece by piece goes on")

            val large = link(Pieces(ArrayDeque(listOf(piece(4, 10), piece(4, 50)))))
            assertIs<End.Overrun>(large.retainAll(5.bytes).fold({ error("over the limit") }, { it }))
            assertSame(PartAlreadyRead, large.readAll(1024.bytes) { it.size }.fold({ error("the rest was told as everything") }, { it }))
        }

    /** A read of everything that was cancelled, or threw, with a part held let go of it too: the rest is never answered as everything. */
    @Test
    fun everythingAskedAgainAfterAReadThatWasCancelledOrThrewWithAPartHeldIsRefused() =
        runTest {
            val thrown = IllegalStateException("the link broke")
            val breaks =
                object : ChunkReads {
                    private var asked = 0

                    override suspend fun next(deadline: Duration): Any =
                        when (++asked) {
                            1 -> piece(4, 10)
                            2 -> throw thrown
                            else -> piece(3, 50)
                        }

                    override fun giveBack(bytes: ReadBuffer) = Unit
                }
            val broken = link(breaks)
            assertSame(thrown, assertFailsWith<IllegalStateException> { broken.retainAll(1024.bytes) })
            assertSame(PartAlreadyRead, broken.retainAll(1024.bytes).fold({ error("the rest was told as everything") }, { it }))

            val hangs =
                object : ChunkReads {
                    private var asked = 0

                    override suspend fun next(deadline: Duration): Any {
                        if (++asked == 1) return piece(4, 10)
                        if (asked == 2) awaitCancellation()
                        return piece(3, 50)
                    }

                    override fun giveBack(bytes: ReadBuffer) = Unit
                }
            val left = link(hangs)
            val reading = launch { left.retainAll(1024.bytes) }
            runCurrent()
            reading.cancelAndJoin()
            assertSame(PartAlreadyRead, left.retainAll(1024.bytes).fold({ error("the rest was told as everything") }, { it }))
        }

    /** Nothing was let go when the first piece alone is over the limit: a larger one has everything. */
    @Test
    fun everythingIsStillThereWhenNothingWasHeld() =
        runTest {
            val link = link(Pieces(ArrayDeque(listOf(piece(8, 10), piece(4, 50)))))
            assertIs<End.Overrun>(link.retainAll(5.bytes).fold({ error("over the limit") }, { it }))
            assertEquals(12, link.readAll(1024.bytes) { it.size.inWholeBytes }.fold({ it }, { error("$it") }))
        }

    @Test
    fun aLinkThatCannotLetItsBuffersGoCopiesEachPieceOnce() =
        runTest {
            val kept =
                link(
                    Pieces(ArrayDeque(listOf(piece(4, 10), piece(2, 20))), hands = false),
                ).retainAll(1024.bytes).fold({ it }, { error("$it") })
            assertEquals(listOf(10, 11, 12, 13, 20, 21), kept.bytesRead(), "a copy: the source's later write is not seen")
            kept.close()
        }

    @Test
    fun aLinkThatCannotLetItsBuffersGoCopiesEachPieceFromItsOwnFactoryAndNoOther() =
        runTest {
            val memory = CountingFactory()
            val other = CountingFactory()
            val kept =
                link(
                    Pieces(ArrayDeque(listOf(piece(4, 10), piece(3, 50), piece(5, 100))), hands = false),
                    memory,
                ).retainAll(1024.bytes).fold({ it }, { error("$it") })
            assertEquals(3, memory.buffers, "one allocation a piece from the link's factory")
            assertEquals(12L, memory.bytesAsked)
            assertEquals(0, other.buffers, "none from any other")
            assertEquals(12L, kept.size.inWholeBytes)
            kept.close()
        }

    @Test
    fun contiguousIsExactlyOneCopyFromTheGivenFactory() =
        runTest {
            val kept =
                link(
                    Pieces(ArrayDeque(listOf(piece(4, 10), piece(3, 50), piece(5, 100)))),
                ).retainAll(1024.bytes).fold({ it }, { error("$it") })
            val factory = CountingFactory()
            val one = kept.contiguous(factory)
            assertEquals(1, factory.buffers, "one buffer")
            assertEquals(12L, factory.bytesAsked, "of the whole body, not a piece")
            assertEquals(12, one.remaining())
            assertEquals(kept.bytesRead(), List(12) { one[it].toInt() })
            kept.close()
            assertEquals(12, one.remaining(), "the joined buffer is the caller's: it outlives the kept pieces")
        }

    @Test
    fun aSinglePieceIsStillCopiedByContiguous() =
        runTest {
            val only = piece(6, 1)
            val kept = link(Pieces(ArrayDeque(listOf(only)))).retainAll(1024.bytes).fold({ it }, { error("$it") })
            val factory = CountingFactory()
            val one = kept.contiguous(factory)
            only.set(0, 55.toByte())
            assertEquals(1, one[0].toInt(), "a copy, not the link's memory")
            assertEquals(1, factory.buffers)
            kept.close()
        }

    @Test
    fun aBodyOverTheLimitFailsBeforeTheOverflowingPieceIsHeldAndReleasesWhatWas() =
        runTest {
            val open = openSegmentCount()
            val failure =
                link(
                    Pieces(ArrayDeque(listOf(piece(4, 1), piece(4, 5), piece(4, 9)))),
                ).retainAll(10.bytes).fold({ error("kept") }, { it })
            val overrun = assertIs<End.Overrun>(failure)
            assertEquals(Limit.MessageBytes, overrun.which)
            assertEquals(10L, overrun.bound)
            assertEquals(open, openSegmentCount(), "what was held is released")
        }

    @Test
    fun aBodyExactlyAtTheLimitIsKept() =
        runTest {
            val kept = link(Pieces(ArrayDeque(listOf(piece(4, 1), piece(4, 5))))).retainAll(8.bytes).fold({ it }, { error("$it") })
            assertEquals(8L, kept.size.inWholeBytes)
            kept.close()
        }

    @Test
    fun aBodyThatEndsAnyOtherWayThanPeerFinishedFailsWithThatEndAndReleasesWhatWasHeld() =
        runTest {
            val open = openSegmentCount()
            val failure =
                link(Pieces(ArrayDeque(listOf(piece(4, 1))), ending = End.WeFinished)).retainAll(1024.bytes).fold({ error("kept") }, { it })
            assertEquals(End.WeFinished, failure)
            assertEquals(open, openSegmentCount())
        }

    @Test
    fun anEmptyBodyIsKeptAsNothing() =
        runTest {
            val kept = link(Pieces(ArrayDeque())).retainAll(1024.bytes).fold({ it }, { error("$it") })
            assertEquals(0L, kept.size.inWholeBytes)
            assertEquals(0, kept.contiguous().remaining())
            kept.close()
        }

    @Test
    fun closeIsOnceAndAUseAfterItThrows() =
        runTest {
            val open = openSegmentCount()
            val kept = link(Pieces(ArrayDeque(listOf(piece(4, 1))))).retainAll(1024.bytes).fold({ it }, { error("$it") })
            kept.close()
            kept.close()
            assertEquals(open, openSegmentCount())
            assertFailsWith<KeptBytesClosed> { kept.size }
            assertFailsWith<KeptBytesClosed> { kept.forEachRun { } }
            assertFailsWith<KeptBytesClosed> { kept.contiguous() }
        }

    @Test
    fun readAllLendsTheSamePiecesForTheBlockAndReleasesThemAfter() =
        runTest {
            val open = openSegmentCount()
            val memory = CountingFactory()
            val total =
                link(Pieces(ArrayDeque(listOf(piece(4, 1), piece(4, 5)))), memory)
                    .readAll(1024.bytes) { all ->
                        assertEquals(open + 2, openSegmentCount(), "both pieces are held for the block")
                        all.size.inWholeBytes
                    }.fold({ it }, { error("$it") })
            assertEquals(8L, total)
            assertEquals(0, memory.buffers)
            assertEquals(open, openSegmentCount(), "released when the block returned")
        }

    @Test
    fun readAllReleasesWhenItsBlockThrows() =
        runTest {
            val open = openSegmentCount()
            assertFailsWith<IllegalStateException> {
                link(Pieces(ArrayDeque(listOf(piece(4, 1))))).readAll(1024.bytes) { error("the block threw") }
            }
            assertEquals(open, openSegmentCount())
        }

    @Test
    fun readAllOverTheLimitDoesNotRunItsBlock() =
        runTest {
            var ran = false
            val failure =
                link(Pieces(ArrayDeque(listOf(piece(4, 1), piece(4, 5))))).readAll(6.bytes) { ran = true }.fold({ error("ran") }, { it })
            assertIs<End.Overrun>(failure)
            assertTrue(!ran)
        }

    /** A piece is an object however few bytes it has: a body that comes an octet at a time is held as few, whatever the limit is. */
    @Test
    fun aBodyInVerySmallPiecesIsHeldInFew() =
        runTest {
            val open = openSegmentCount()
            for (hands in listOf(true, false)) {
                val memory = CountingFactory()
                val kept =
                    link(
                        Pieces(ArrayDeque(List(4000) { piece(1, it) }), hands),
                        memory,
                    ).retainAll(1.MiB).fold({ it }, { error("$it") })
                assertTrue(openSegmentCount() - open <= 32 + 4 + 1, "${openSegmentCount() - open} pieces hold 4000 octets")
                assertTrue(memory.bytesAsked <= 3 * 4000, "${memory.bytesAsked} bytes hold 4000 octets")
                assertEquals(List(4000) { it.toByte().toInt() }, kept.bytesRead(), "in order")
                kept.close()
                assertEquals(open, openSegmentCount(), "closing gave everything back")
            }
        }

    /** Large and small ones in turn: nothing is out of order, what is joined fills its buffers, and a large one costs its size at most twice. */
    @Test
    fun smallPiecesBetweenLargeOnesAreJoinedInOrderAndWasteNothing() =
        runTest {
            val open = openSegmentCount()
            val memory = CountingFactory()
            val sizes = List(600) { if (it % 3 == 0) 1500 else 1 + it % 5 }
            var at = 0
            val all = sizes.map { size -> piece(size, at).also { at += size } }
            val kept = link(Pieces(ArrayDeque(all)), memory).retainAll(1.MiB).fold({ it }, { error("$it") })
            assertEquals(List(at) { it.toByte().toInt() }, kept.bytesRead(), "in order")
            assertTrue(openSegmentCount() - open <= 32 + 2 * at / 1024, "${openSegmentCount() - open} pieces hold $at octets")
            assertTrue(memory.bytesAsked <= 2 * at, "${memory.bytesAsked} bytes were copied into for $at octets")
            kept.close()
            assertEquals(open, openSegmentCount())
        }

    /** What was joined is let go of with the rest when the body does not fit. */
    @Test
    fun joinedPiecesGoBackWhenTheBodyIsOverTheLimit() =
        runTest {
            val open = openSegmentCount()
            val large = link(Pieces(ArrayDeque(List(3000) { piece(1, it) })))
            assertIs<End.Overrun>(large.retainAll(2000.bytes).fold({ error("kept") }, { it }))
            assertEquals(open, openSegmentCount())
            assertSame(PartAlreadyRead, large.retainAll(4000.bytes).fold({ error("the rest was told as everything") }, { it }))
        }
}
