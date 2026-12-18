package com.ditchoom.io.chunk

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** [PackingWriter.writeNow] on a socket that takes a gather only when the test says so. */
class NowWriteTests {
    private class Sink : GatherSink {
        lateinit var writer: PackingWriter
        var starts = GatherStart.Now
        var gathers = 0
        var closed = 0
        var cancelledCallers = CancelledCaller.Leaves
        val sent = mutableListOf<String>()

        override val start: GatherStart get() = starts

        override val cancelledCaller: CancelledCaller get() = cancelledCallers

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            gathers++
        }

        override fun takenCancelled() {
            closed++
        }

        fun takeAll() {
            var write: PendingWrite? = writer.stagedFirst
            var bytes = 0L
            repeat(writer.stagedCount) {
                sent += write!!.buffer.let { b -> CharArray(b.remaining()) { b[it].toInt().toChar() }.concatToString() }
                bytes += write!!.unsent
                write = write!!.nextInBatch
            }
            writer.gatherDone(bytes)
        }
    }

    private class Refused : IllegalStateException()

    private val sink = Sink()
    private val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }

    @Test
    fun aWriteTheSocketDidNotTakeAtOnceWaitsForIt() =
        runTest {
            val now = assertIs<NowWrite>(writer.writeNow(bytesOf("a")))
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { now.await() }
            assertSame(NotNow, writer.writeNow(bytesOf("b")), "the link is busy")
            sink.takeAll()
            waiting.await()
            assertIs<NowWrite>(writer.writeNow(bytesOf("c")))
            sink.takeAll()
            assertEquals(listOf("a", "c"), sink.sent)
        }

    @Test
    fun aWriteTakenBeforeItsCallerWaitsIsOver() =
        runTest {
            val now = assertIs<NowWrite>(writer.writeNow(bytesOf("a")))
            sink.takeAll()
            now.await()
            assertIs<NowWrite>(writer.writeNow(bytesOf("b")))
        }

    @Test
    fun aCallerCancelledWhileItsBytesAreInFlightClosesTheLinkAndItsWriteIsNotReusedBeforeItsEnd() =
        runTest {
            val now = assertIs<NowWrite>(writer.writeNow(bytesOf("a")))
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { now.await() }
            waiting.cancel()
            waiting.join()
            assertEquals(0, sink.closed, "a cancel ends no link")
            assertEquals(false, now.claim(), "its bytes are in flight still")
            writer.gatherFailed(Refused())
            assertEquals(true, now.claim())
        }

    @Test
    fun aFailureIsTheWaitersOnce() =
        runTest {
            val now = assertIs<NowWrite>(writer.writeNow(bytesOf("a")))
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { now.await() } }
            writer.gatherFailed(Refused())
            assertFailsWith<Refused> { waiting.await().getOrThrow() }
            assertSame(NotNow, writer.writeNow(bytesOf("b")), "the link is closed")
        }

    @Test
    fun aLinkThatWouldHaveTheCallerWaitATurnIsLeftAsItWas() =
        runTest {
            sink.starts = GatherStart.AfterCallersTurn
            assertSame(NotNow, writer.writeNow(bytesOf("a")))
            assertEquals(0, sink.gathers)
            sink.starts = GatherStart.Now
            assertIs<NowWrite>(writer.writeNow(bytesOf("b")))
        }

    @Test
    fun aCancelledCallerWhoseGatherReadsItsMemoryLeavesOnlyOnceTheGatherIsOverAndItsWriteIsThenFree() =
        runTest {
            sink.cancelledCallers = CancelledCaller.WaitsForTheGather
            val now = assertIs<NowWrite>(writer.writeNow(bytesOf("a")))
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { now.await() }
            waiting.cancel()
            runCurrent()
            assertEquals(1, sink.closed, "the gather reads the caller's memory in place and cannot be copied: the link ends")
            assertEquals(false, waiting.isCompleted, "the caller returned while the kernel still read its buffer")
            sink.takeAll()
            runCurrent()
            assertEquals(true, waiting.isCancelled && waiting.isCompleted)
            // Free again, and the next caller's write is its own: nothing of the first one's end is left to find it.
            val next = assertIs<NowWrite>(writer.writeNow(bytesOf("b")))
            assertSame(next, next.look(), "the first write's end must not end the next one")
            sink.takeAll()
            assertSame(Unit, next.look())
        }

    @Test
    fun aCancelledCallerWhoseGatherFailsLeavesWhenItFails() =
        runTest {
            sink.cancelledCallers = CancelledCaller.WaitsForTheGather
            val now = assertIs<NowWrite>(writer.writeNow(bytesOf("a")))
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { now.await() }
            waiting.cancel()
            runCurrent()
            assertEquals(false, waiting.isCompleted)
            writer.gatherFailed(Refused())
            runCurrent()
            assertEquals(true, waiting.isCompleted)
        }
}
