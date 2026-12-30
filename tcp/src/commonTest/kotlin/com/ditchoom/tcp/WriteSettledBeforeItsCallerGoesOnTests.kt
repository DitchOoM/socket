@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.chunk.CancelledCaller
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.chunk.StagedPieces
import com.ditchoom.sansio.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A bounded write whose caller stops waiting, on a socket that takes bytes only when the test says so, reading them where the caller has them:
 * with nothing out the link is as it was, and the finish and a later write go on; with a part out the link ends. By hand: no thread, and no
 * time goes by.
 */
class WriteSettledBeforeItsCallerGoesOnTests {
    private enum class Shape { OneBuffer, Group, MoreThanOneGather, Staged }

    private enum class Leaves { BoundPassedAtTheCall, BoundBelowNothing, BoundPassesLater, CancelledAtTheCall, CancelledLater }

    private enum class Link { Free, Busy }

    /** Takes [atOnce] bytes as a gather is handed to it, and the rest when the test asks. */
    private class HeldSocket(
        private val atOnce: Int = 0,
    ) : GatherSink {
        val writer = PackingWriter(this) { cont, result -> cont.resumeWith(result) }
        val wire = StringBuilder()
        var ended = false
        private var inFlight = false

        override val cancelledCaller = CancelledCaller.WaitsForTheGather

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            inFlight = true
            if (atOnce > 0 && wire.isEmpty()) takes(atOnce)
        }

        override fun abandoned(expired: Boolean) {
            if (inFlight) inFlight = writer.sweepOwned()
        }

        /** The loop's next turn, once the link was ended: its gather fails. */
        fun ends() {
            if (!ended) return
            inFlight = false
            writer.gatherFailed(IllegalStateException("the link ended"))
        }

        override fun takenCancelled() {
            ended = true
        }

        private fun takes(most: Int) {
            inFlight = false
            var w: PendingWrite? = writer.stagedFirst
            var left = most
            repeat(writer.stagedCount) {
                val at = w!!
                val here = minOf(left, at.unsent)
                for (i in 0 until here) {
                    wire.append(
                        at.buffer[at.unsentFrom + i]
                            .toInt()
                            .toChar(),
                    )
                }
                left -= here
                w = at.nextInBatch
            }
            if (writer.advance((most - left).toLong())) inFlight = true
        }

        fun takesAll() {
            while (inFlight) takes(Int.MAX_VALUE)
        }
    }

    private object PiecesOfTwo : StagedPieces {
        override fun takes(buffer: ReadBuffer) = true

        override val bytes = 2

        override fun put(
            source: ReadBuffer,
            from: Int,
            length: Int,
        ): ReadBuffer = BufferFactory.managed().allocate(length.bytes).also { it.set(0, source, from, length) }
    }

    /** [letters] in the caller's memory, which is the caller's again, to write over, once [write] returned. */
    private suspend fun lent(
        letters: String,
        /** Whether each letter is a buffer of its own. */
        apart: Boolean = true,
        write: suspend (List<ReadBuffer>) -> Written,
    ): Written {
        val memory = BufferFactory.managed().allocate(letters.length.bytes)
        letters.forEach { memory.writeByte(it.code.toByte()) }
        memory.resetForRead()
        val each = if (apart) 1 else letters.length
        try {
            return write(List(letters.length / each) { memory.slice(it * each, each, memory.byteOrder) })
        } finally {
            for (i in letters.indices) memory.set(i, '!'.code.toByte())
        }
    }

    private suspend fun PackingWriter.message(
        shape: Shape,
        bound: Duration,
        clock: Clock,
    ): Written =
        when (shape) {
            Shape.OneBuffer -> lent("aaa", apart = false) { writeWithin(it[0], bound, clock) }
            Shape.Group -> lent("aaa") { writeGroupWithin(it, bound, clock) }
            Shape.MoreThanOneGather -> lent("a".repeat(MORE_THAN_ONE_GATHER)) { writeGroupWithin(it, bound, clock) }
            Shape.Staged -> lent("aaa") { writeStagedWithin(it, PiecesOfTwo, bound, clock) }
        }

    private companion object {
        /** An operating system takes 1024 buffers in one call. */
        const val MORE_THAN_ONE_GATHER = 1026
    }

    private fun CoroutineScope.started(block: suspend () -> Written): Deferred<Result<Written>> =
        async(start = CoroutineStart.UNDISPATCHED) { runCatching { block() } }

    @Test
    fun withNothingOutTheFinishAndALaterWriteGoOn() =
        runTest {
            for (shape in Shape.entries) {
                for (leaves in Leaves.entries) {
                    for (link in Link.entries) nothingIsLeft(shape, leaves, link)
                }
            }
        }

    private suspend fun TestScope.nothingIsLeft(
        shape: Shape,
        leaves: Leaves,
        link: Link,
    ) {
        val case = "$shape, $leaves, link $link"
        val socket = HeldSocket()
        val ahead = if (link == Link.Busy) "-" else ""
        if (link == Link.Busy) started { lent("-") { Written.whole(socket.writer.write(it[0])) } }
        val clock = HandClock()
        // Not a child of the test: a write that never ends fails its case, and the test still ends.
        val caller = CoroutineScope(coroutineContext.minusKey(Job) + Job())
        if (leaves == Leaves.CancelledAtTheCall) caller.cancel()
        val write =
            when (leaves) {
                Leaves.BoundPassedAtTheCall -> caller.started { socket.writer.message(shape, Duration.ZERO, MonotonicClock) }
                Leaves.BoundBelowNothing -> caller.started { socket.writer.message(shape, (-1).milliseconds, MonotonicClock) }
                Leaves.BoundPassesLater, Leaves.CancelledAtTheCall, Leaves.CancelledLater ->
                    caller.started { socket.writer.message(shape, 5.milliseconds, clock) }
            }
        runCurrent()
        when (leaves) {
            Leaves.BoundPassesLater -> clock.advance(6.milliseconds)
            Leaves.CancelledLater -> caller.cancel()
            Leaves.BoundPassedAtTheCall, Leaves.BoundBelowNothing, Leaves.CancelledAtTheCall -> Unit
        }
        runCurrent()
        assertTrue(write.isCompleted, "$case: the caller may leave")
        if (leaves != Leaves.CancelledAtTheCall && leaves != Leaves.CancelledLater) {
            assertEquals(Written.Nothing, write.await().getOrThrow(), case)
        }
        val next = started { lent("bbb") { socket.writer.writeGroupWithin(it, Duration.INFINITE, clock) } }
        val finish = started { socket.writer.endWrites().let { Written.whole(0) } }
        socket.takesAll()
        runCurrent()
        assertEquals("${ahead}bbb", socket.wire.toString(), case)
        assertTrue(next.isCompleted, "$case: the next write goes")
        assertTrue(finish.isCompleted, "$case: the finish comes")
        assertFalse(socket.ended, case)
        assertTrue(finish.await().isSuccess, case)
    }

    @Test
    fun withAPartOutTheLinkEnds() =
        runTest {
            for (shape in listOf(Shape.OneBuffer, Shape.Group)) {
                for (bound in listOf(Duration.ZERO, (-1).milliseconds)) {
                    val socket = HeldSocket(atOnce = 1)
                    val said = started { socket.writer.message(shape, bound, MonotonicClock) }
                    runCurrent()
                    assertFalse(said.isCompleted, "$shape, $bound: its memory is read until the link's gather is over")
                    socket.ends()
                    runCurrent()
                    assertTrue(said.isCompleted, "$shape, $bound: the caller may leave")
                    socket.takesAll()
                    assertEquals(Written.passed(left = 1), said.await().getOrThrow(), "$shape, $bound")
                    assertTrue(socket.ended, "$shape, $bound")
                    assertEquals("a", socket.wire.toString(), "$shape, $bound")
                }
            }
        }
}
