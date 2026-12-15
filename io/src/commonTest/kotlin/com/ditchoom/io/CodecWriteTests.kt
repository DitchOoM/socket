@file:OptIn(InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * `write(codec, value)` on a link that batches: a burst is one operating-system call, a value over the room continues in a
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
        val calls = mutableListOf<ByteArray>()
        val held = mutableListOf<CompletableDeferred<Unit>>()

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
                calls.add(bytesOf(listOf(bytes)))
                Unit
            } else {
                NotNow
            }

        override fun nowGroup(buffers: List<ReadBuffer>): Any =
            if (takesAtOnce) {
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
    ): ByteOut {
        val sends =
            ChunkedSends(route, { throw it }, { BufferFactory.Default }, budget, StandardTestDispatcher(scope.testScheduler))
        return object : ByteOut {
            override val writePolicy: Deadline = Deadline.UntilClosed
            override val scopedSends: ScopedSends = sends
        }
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
                repeat(100) { assertTrue(out.write(codec, it).isOk()) }
                assertEquals(0, route.calls.size, "nothing leaves while the writer's turn runs")
            }
            advanceUntilIdle()
            assertEquals(1, route.calls.size, "one call for the burst")
            assertEquals((0 until 100).toList(), indexesIn(route.calls.single(), 64))
        }

    @Test
    fun aBurstPastARunLeavesInOneGatherOfSeveralRuns() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val out = link(route, scope = this)
            val codec = Message(5000)
            launch { repeat(10) { assertTrue(out.write(codec, it).isOk()) } }
            advanceUntilIdle()
            assertEquals(1, route.calls.size, "one gather for the runs")
            assertEquals((0 until 10).toList(), indexesIn(route.calls.single(), 5000))
        }

    @Test
    fun aLargeValueIsWrittenWholeBetweenTheSmallOnesBeforeAndAfter() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val out = link(route, scope = this)
            val small = Message(64)
            val large = Message(200_000)
            launch {
                repeat(3) { assertTrue(out.write(small, it).isOk()) }
                assertTrue(out.write(large, 3).isOk())
                repeat(3) { assertTrue(out.write(small, 4 + it).isOk()) }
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
                val size = if (index == 3) 200_000 else 64
                order.add(index)
                sizes.add(size)
                at += size
            }
            assertEquals((0..6).toList(), order, "order kept across mixed small and large writes")
            assertEquals(all.size, at)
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
                        assertTrue(out.write(codec, it).isOk())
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
        }

    @Test
    fun aSendAfterWritesLeavesAfterThem() =
        runTest {
            val route = FakeRoute(takesAtOnce = true)
            val out = link(route, scope = this)
            val codec = Message(64)
            launch {
                assertTrue(out.write(codec, 1).isOk())
                val plain = BufferFactory.Default.allocate(4.bytes)
                plain.writeInt(2)
                plain.resetForRead()
                assertTrue(out.send(plain).isOk())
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
        }

    private fun com.ditchoom.outcome.Outcome<Unit>.isOk(): Boolean = fold({ true }, { false })
}
