package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.Take
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class ByteStreamContractTests {
    /** A sink that answers each write from [script], taking at most the scripted count. */
    private class ScriptedSink(
        private val script: List<Step>,
    ) : ByteSink {
        sealed interface Step {
            class Take(
                val max: Int,
            ) : Step

            data object Stall : Step

            class End(
                val end: com.ditchoom.outcome.End,
            ) : Step
        }

        var calls = 0
        var taken = 0
        override val isOpen: Boolean = true
        override val writePolicy: Deadline = Deadline.UntilClosed

        override suspend fun write(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult =
            when (val step = script[calls++]) {
                is Step.Take -> {
                    val n = minOf(step.max, buffer.remaining())
                    buffer.position(buffer.position() + n)
                    taken += n
                    WriteResult.Wrote.of(n, buffer.remaining())
                }
                Step.Stall -> WriteResult.TimedOut(buffer.remaining())
                is Step.End -> WriteResult.Ended(step.end)
            }
    }

    private fun bytes(n: Int): ReadBuffer = "x".repeat(n).toReadBuffer()

    private fun <R> Outcome<R>.failure(): Failure = fold({ error("expected a failure") }, { it })

    @Test
    fun wroteIsOnlyMadeFromAtLeastOneByte() {
        assertIs<WriteResult.Wrote>(WriteResult.Wrote.of(1, 9))
        assertEquals(3, (WriteResult.Wrote.of(3, 0) as WriteResult.Wrote).count)
        val none = WriteResult.Wrote.of(0, 7)
        assertIs<WriteResult.TimedOut>(none)
        assertEquals(7, none.pending)
        assertIs<WriteResult.TimedOut>(WriteResult.Wrote.of(-1, 2))
    }

    @Test
    fun aWriteOfNothingIsNotATimeout() {
        assertSame(WriteResult.NothingToWrite, WriteResult.Wrote.of(0, 0))
        assertSame(WriteResult.NothingToWrite, WriteResult.Wrote.of(-1, 0))
    }

    @Test
    fun aSmallWriteAnswersOneSharedResultAndALargeOneItsOwnCount() {
        assertSame(WriteResult.Wrote.of(64, 0), WriteResult.Wrote.of(64, 3))
        assertEquals(64, (WriteResult.Wrote.of(64, 0) as WriteResult.Wrote).count)
        assertEquals(1, (WriteResult.Wrote.of(1, 0) as WriteResult.Wrote).count)
        assertEquals(512, (WriteResult.Wrote.of(512, 0) as WriteResult.Wrote).count)
        assertEquals(513, (WriteResult.Wrote.of(513, 0) as WriteResult.Wrote).count)
        assertEquals(1 shl 20, (WriteResult.Wrote.of(1 shl 20, 0) as WriteResult.Wrote).count)
    }

    @Test
    fun deadlineWithinAndUntilClosedMapToDurations() {
        assertEquals(5.seconds, Deadline.Within(5.seconds).toDuration())
        assertEquals(Duration.INFINITE, Deadline.UntilClosed.toDuration())
    }

    @Test
    fun writeFullyResumesAfterPartialWritesAndCountsBytes() =
        runTest {
            val sink = ScriptedSink(listOf(ScriptedSink.Step.Take(3), ScriptedSink.Step.Take(4), ScriptedSink.Step.Take(100)))
            val result = sink.writeFully(bytes(10))
            assertEquals(10, result.fold({ it.count }, { error("failed: $it") }))
            assertEquals(3, sink.calls)
        }

    @Test
    fun writeFullyAnswersDeadlinePassedWhenTheSinkStalls() =
        runTest {
            val sink = ScriptedSink(listOf(ScriptedSink.Step.Take(4), ScriptedSink.Step.Stall))
            val failure = sink.writeFully(bytes(10)).failure()
            assertIs<DeadlinePassed>(failure)
            assertEquals(4L, failure.bytesTaken)
        }

    @Test
    fun writeFullyAnswersTheEndTheStreamReached() =
        runTest {
            val sink = ScriptedSink(listOf(ScriptedSink.Step.End(End.PeerFinished)))
            assertSame(End.PeerFinished, sink.writeFully(bytes(2)).failure())
        }

    @Test
    fun writeFullyOfAnEmptyBufferNeverWrites() =
        runTest {
            val sink = ScriptedSink(emptyList())
            assertEquals(0, sink.writeFully(bytes(0)).fold({ it.count }, { -1 }))
            assertTrue(sink.calls == 0)
        }
}
