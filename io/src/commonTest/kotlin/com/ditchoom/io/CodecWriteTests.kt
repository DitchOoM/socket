@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.pool.SegmentsGone
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.buffer.writeText
import com.ditchoom.io.chunk.EarlyRuns
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * `queue(value, codec)` on a link that batches: a burst is one operating-system call, a value over the room continues in a
 * fresh run, a large value is written whole in its place in the order, and a writer past the budget waits for the drain.
 */
class CodecWriteTests {
    /** A message of [size] bytes: its index first, then the index's low byte, so a lost or reordered message shows. */
    private class Message(
        val size: Int,
    ) : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(size.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
            repeat(size - 4) { buffer.writeByte(value.toByte()) }
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt().also { buffer.position(buffer.position() + size - 4) }
    }

    /** What the link took, as the operating-system calls it made: each call's bytes. */
    private class FakeRoute(
        private val takesAtOnce: Boolean,
    ) : WriteRoute {
        @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
        override val clock: Clock = VirtualClock()

        val calls = mutableListOf<ByteArray>()
        val held = mutableListOf<CompletableDeferred<Unit>>()

        /** The buffers handed to [now], by identity: a zero-copy write hands over the caller's own runs. */
        val seen = mutableListOf<ReadBuffer>()

        private fun bytesOf(buffers: List<ReadBuffer>): ByteArray {
            val out = ArrayList<Byte>()
            for (b in buffers) {
                val at = b.position()
                while (b.hasRemaining()) out.add(b.readByte())
                b.position(at)
            }
            return out.toByteArray()
        }

        override fun now(bytes: ReadBuffer): Any =
            if (takesAtOnce) {
                seen.add(bytes)
                calls.add(bytesOf(listOf(bytes)))
                Unit
            } else {
                NotNow
            }

        override fun nowGroup(buffers: List<ReadBuffer>): Any =
            if (takesAtOnce) {
                seen.addAll(buffers)
                calls.add(bytesOf(buffers))
                Unit
            } else {
                NotNow
            }

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = writeGroup(listOf(bytes), deadline)

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) {
            val gate = CompletableDeferred<Unit>()
            held.add(gate)
            gate.await()
            calls.add(bytesOf(buffers))
        }
    }

    private fun link(
        route: WriteRoute,
        budget: SendBudget = SendBudget.Default,
        scope: TestScope,
        memory: BufferFactory = BufferFactory.Default,
        failures: ThrownFailures = ThrownFailures { throw it },
    ): ByteOut {
        val sends =
            ChunkedSends(route, failures, { memory }, { budget }, StandardTestDispatcher(scope.testScheduler))
        return object : ByteOut {
            override val writePolicy: Deadline = Deadline.UntilClosed
            override val scopedSends: ScopedSends = sends
        }
    }

    /** The default factory's runs, counting what is allocated and what is freed (a run's first free only). */
    private class CountingFactory : BufferFactory by BufferFactory.Default {
        val made = mutableListOf<Counted>()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = Counted(BufferFactory.Default.allocate(size, byteOrder)).also { made.add(it) }

        val outstanding: Int get() = made.count { it.frees == 0 }

        class Counted(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner {
            var frees = 0

            override fun freeNativeMemory() {
                frees++
                inner.freeNativeMemory()
            }
        }
    }

    /**
     * Closes the link and lets its flush finish, so the runs it still holds go back: a test that leaves them held fails the
     * wasm linear-memory guard (run 49446333893: 327688 bytes kept, bound 131072).
     */
    private fun TestScope.release(
        out: ByteOut,
        route: FakeRoute,
    ) {
        out.scopedSends.closeAfterFlush(Deadline.UntilClosed) { }
        while (true) {
            advanceUntilIdle()
            val gate = route.held.firstOrNull { !it.isCompleted } ?: break
            gate.complete(Unit)
        }
    }

    private companion object {
        /**
         * More than two runs (16 KiB each), so it is written whole outside them. The buffer library keeps the links it encoded into for the next
         * message, and the wasm linear-memory guard counts them as kept: 200 000 B was 204 800 kept against a bound of 131 072.
         */
        const val LARGE = 40_000
    }

    private fun indexesIn(
        bytes: ByteArray,
        size: Int,
    ): List<Int> {
        assertEquals(0, bytes.size % size, "whole messages only: ${bytes.size} bytes of $size")
        return List(bytes.size / size) { i ->
            val at = i * size
            ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
                ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)
        }
    }

    @Test
    fun aBurstOfSmallWritesIsOneCallAtTheEndOfTheTurn() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val out = link(route, scope = this)
            val codec = Message(64)
            launch {
                repeat(100) { assertTrue(out.queue(it, codec).isOk()) }
                assertEquals(0, route.calls.size, "nothing leaves while the writer's turn runs")
            }
            advanceUntilIdle()
            assertEquals(1, route.calls.size, "one call for the burst")
            assertEquals((0 until 100).toList(), indexesIn(route.calls.single(), 64))
            release(out, route)
        }

    /** A dispatcher whose threads are gone from [close] on, as a closed executor's: what comes then is cancelled and runs elsewhere. */
    private class Closeable(
        private val inner: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        private var closed = false

        fun close() {
            closed = true
        }

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (closed) context.cancel()
            inner.dispatch(context, block)
        }
    }

    @Test
    fun aWriterWhoseThreadsAreGoneLeavesNoOtherWriterWaiting() =
        runTest {
            val route = FakeRoute(takesAtOnce = false)
            val out = link(route, scope = this, failures = { LinkFailures.lost })
            val codec = Message(64)
            val first = Closeable(StandardTestDispatcher(testScheduler))
            launch(first) {
                assertTrue(out.queue(1, codec).isOk())
                // The flush has its turn already; the write it starts comes to threads that are gone.
                first.close()
            }.join()
            val second = async { out.write { writeInt(2) } }
            advanceUntilIdle()
            assertTrue(second.isCompleted, "the writer behind the first waits for a write nobody makes")
            assertFalse(second.await().isOk())
            release(out, route)
        }

    @Test
    fun aBuilderWriteIsBuiltInTheLinksMemoryAndWrittenWhereItWasBuilt() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val memory = CountingFactory()
            val out = link(route, scope = this, memory = memory)
            assertTrue(out.memory === memory, "the link answers its own memory")
            val open = openSegmentCount()
            assertTrue(
                out
                    .write {
                        writeInt(42)
                        writeText("hi")
                    }.isOk(),
            )
            assertEquals(listOf(listOf<Byte>(0, 0, 0, 42, 'h'.code.toByte(), 'i'.code.toByte())), route.calls.map { it.toList() })
            assertEquals(1, route.seen.size)
            // No copy: the buffer the link was handed is one of the link's own memory's runs, the one the builder wrote.
            assertTrue(memory.made.any { it === route.seen[0] }, "handed over in place, from the link's memory")
            assertEquals(open, openSegmentCount(), "the built segments were taken over and closed")
        }

    @Test
    fun aBuilderThatThrowsSendsNothingGivesItsMemoryBackAndTheLinkGoesOn() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val out = link(route, scope = this)
            val open = openSegmentCount()
            val boom = IllegalStateException("refused")
            val refused =
                out.write {
                    writeInt(1)
                    throw boom
                }
            assertSame(boom, notEncodedCause(refused))
            assertTrue(route.calls.isEmpty())
            assertEquals(open, openSegmentCount())
            // The link is as it was: the next write is sent.
            assertTrue(out.write { writeInt(2) }.isOk())
            assertEquals(1, route.calls.size)
        }

    @Test
    fun segmentsAreWrittenInPlaceInOrderAndTakenOver() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val out = link(route, scope = this)
            val first =
                BufferFactory.Default.allocate(3.bytes).apply {
                    writeByte(1)
                    writeByte(2)
                    writeByte(3)
                    resetForRead()
                }
            val second =
                BufferFactory.Default.allocate(2.bytes).apply {
                    writeByte(4)
                    writeByte(5)
                    resetForRead()
                }
            var released = 0
            val segments = foreignByteSegments(listOf(first, second)) { released++ }
            assertTrue(out.write(segments).isOk())
            assertEquals(listOf(listOf<Byte>(1, 2, 3, 4, 5)), route.calls.map { it.toList() })
            assertTrue(route.seen[0] === first && route.seen[1] === second, "the runs themselves went to the link: no copy")
            assertEquals(2, released, "taken over: every run went back once the link had it")
            assertFailsWith<SegmentsGone> { segments.size }
        }

    @Test
    fun aBurstPastARunLeavesInOneGatherOfSeveralRuns() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            // The default lets a turn's first run leave early; every run in one gather is EarlyRuns.Never.
            val out = link(route, SendBudget(highBytes = 256 * 1024, lowBytes = 64 * 1024, early = EarlyRuns.Never), scope = this)
            val codec = Message(5000)
            launch { repeat(10) { assertTrue(out.queue(it, codec).isOk()) } }
            advanceUntilIdle()
            assertEquals(1, route.calls.size, "one gather for the runs")
            assertEquals((0 until 10).toList(), indexesIn(route.calls.single(), 5000))
            release(out, route)
        }

    @Test
    fun aLargeValueIsWrittenWholeBetweenTheSmallOnesBeforeAndAfter() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val out = link(route, scope = this)
            val small = Message(64)
            val large = Message(LARGE)
            launch {
                repeat(3) { assertTrue(out.queue(it, small).isOk()) }
                assertTrue(out.queue(3, large).isOk())
                repeat(3) { assertTrue(out.queue(4 + it, small).isOk()) }
                assertTrue(out.flush().isOk())
            }
            // The large one is encoded on the worker and written by route.writeGroup/write, which the fake holds.
            while (true) {
                advanceUntilIdle()
                val gate = route.held.firstOrNull { !it.isCompleted } ?: break
                gate.complete(Unit)
            }
            val all = route.calls.fold(ByteArray(0)) { a, b -> a + b }
            val sizes = mutableListOf<Int>()
            var at = 0
            val order = mutableListOf<Int>()
            while (at < all.size) {
                val index = indexesIn(all.copyOfRange(at, at + 4), 4).single()
                val size = if (index == 3) LARGE else 64
                order.add(index)
                sizes.add(size)
                at += size
            }
            assertEquals((0..6).toList(), order, "order kept across mixed small and large writes")
            assertEquals(all.size, at)
            release(out, route)
        }

    @Test
    fun aWriterPastTheHighMarkWaitsForTheDrainAndNothingIsLostOrReordered() =
        runTest {
            val route = FakeRoute(takesAtOnce = false)
            val budget = SendBudget(highBytes = 8 * 1024, lowBytes = 2 * 1024, runBytes = 4 * 1024)
            val out = link(route, budget, this)
            val codec = Message(1024)
            var written = 0
            val writer =
                launch {
                    repeat(40) {
                        assertTrue(out.queue(it, codec).isOk())
                        written++
                    }
                }
            runCurrent()
            assertFalse(writer.isCompleted, "the writer is parked at the high mark")
            assertEquals(8, written, "it stopped at the high mark: eight 1 KiB messages are owed")
            assertEquals(1, route.held.size, "the owed bytes are in one write in flight")
            while (!writer.isCompleted) {
                route.held.firstOrNull { !it.isCompleted }?.complete(Unit)
                runCurrent()
            }
            assertEquals(40, written)
            while (route.held.any { !it.isCompleted }) {
                route.held.first { !it.isCompleted }.complete(Unit)
                runCurrent()
            }
            val seen = route.calls.fold(ByteArray(0)) { a, b -> a + b }
            assertEquals((0 until 40).toList(), indexesIn(seen, 1024))
            release(out, route)
        }

    @Test
    fun aSendAfterWritesLeavesAfterThem() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val out = link(route, scope = this)
            val codec = Message(64)
            launch {
                assertTrue(out.queue(1, codec).isOk())
                val plain = BufferFactory.Default.allocate(4.bytes)
                plain.writeInt(2)
                plain.resetForRead()
                assertTrue(out.write(plain).isOk())
            }
            while (true) {
                advanceUntilIdle()
                val gate = route.held.firstOrNull { !it.isCompleted } ?: break
                gate.complete(Unit)
            }
            val all = route.calls.fold(ByteArray(0)) { a, b -> a + b }
            assertEquals(68, all.size)
            assertEquals(1, indexesIn(all.copyOfRange(0, 4), 4).single())
            assertEquals(2, indexesIn(all.copyOfRange(64, 68), 4).single())
            release(out, route)
        }

    @Test
    fun aCloseInTheTurnOfAWriteLeavesEveryByteBeforeTheLinkCloses() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val memory = CountingFactory()
            val out = link(route, scope = this, memory = memory)
            val codec = Message(64)
            var closedAfter = -1
            var returned = false
            launch {
                repeat(100) { assertTrue(out.queue(it, codec).isOk()) }
                // The link's close, in the same turn as the writes: it returns at once, the flush finishes in the background.
                assertTrue(out.scopedSends.closeAfterFlush(Deadline.UntilClosed) { closedAfter = route.calls.sumOf { it.size } })
                returned = true
                assertEquals(-1, closedAfter, "the close has not run yet: the link closes after the flush")
            }
            advanceUntilIdle()
            assertTrue(returned)
            assertEquals(100 * 64, closedAfter, "every byte was handed over before the link closed")
            assertEquals((0 until 100).toList(), indexesIn(route.calls.fold(ByteArray(0)) { a, b -> a + b }, 64))
            assertEquals(0, memory.outstanding, "every run went back")
            assertFalse(out.queue(1, codec).isOk(), "a write after the close fails")
        }

    @Test
    fun aCloseWhileTheLinkIsSlowWaitsInTheBackgroundAndASecondCloseDoesNotWait() =
        runTest {
            val route = FakeRoute(takesAtOnce = false)
            val memory = CountingFactory()
            val out = link(route, scope = this, memory = memory)
            val codec = Message(64)
            var closes = 0
            launch {
                repeat(10) { assertTrue(out.queue(it, codec).isOk()) }
                assertTrue(out.scopedSends.closeAfterFlush(Deadline.UntilClosed) { closes++ })
                assertFalse(out.scopedSends.closeAfterFlush(Deadline.UntilClosed) { closes++ }, "a second close closes at once")
            }
            runCurrent()
            assertEquals(0, closes, "the write is still in flight: the link has not closed")
            route.held.single().complete(Unit)
            advanceUntilIdle()
            assertEquals(1, closes)
            assertEquals(0, memory.outstanding, "every run went back")
        }

    @Test
    fun aFlushThatFailsAtCloseReportsItClosesTheLinkAndFreesEveryRun() =
        runTest {
            val boom = IllegalStateException("peer reset")
            val route =
                object : WriteRoute {
                    @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
                    override val clock: Clock = VirtualClock()

                    override fun now(bytes: ReadBuffer): Any = boom

                    override fun nowGroup(buffers: List<ReadBuffer>): Any = boom

                    override suspend fun writeGroup(
                        buffers: List<ReadBuffer>,
                        deadline: Duration,
                    ) {
                        for (bytes in buffers) write(bytes, deadline)
                    }

                    override suspend fun write(
                        bytes: ReadBuffer,
                        deadline: Duration,
                    ) = throw boom
                }
            val memory = CountingFactory()
            val reported = mutableListOf<Throwable>()
            val out =
                link(
                    route,
                    scope = this,
                    memory = memory,
                    failures =
                        ThrownFailures {
                            reported.add(it)
                            LinkFailures.peerReset
                        },
                )
            val codec = Message(64)
            var closed = false
            launch {
                repeat(50) { assertTrue(out.queue(it, codec).isOk()) }
                out.scopedSends.closeAfterFlush(Deadline.UntilClosed) { closed = true }
            }
            advanceUntilIdle()
            assertTrue(closed, "the link closed: no hang")
            assertTrue(reported.isNotEmpty() && reported.all { it === boom }, "the failure was reported: $reported")
            assertEquals(0, memory.outstanding, "no run leaked")
        }

    private fun com.ditchoom.outcome.Outcome<Unit, Failure>.isOk(): Boolean = fold({ true }, { false })

    private fun notEncodedCause(answer: com.ditchoom.outcome.Outcome<Unit, Failure>): Throwable? =
        answer.fold({ null }, { (it as? com.ditchoom.outcome.NotEncoded)?.cause })
}
