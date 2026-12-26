package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A sink the test completes by hand: every interleaving of write, completion, cancel and close is chosen, not raced. */
private class ManualSink : GatherSink {
    lateinit var writer: PackingWriter
    val gathers = mutableListOf<List<String>>()
    var takenCancels = 0
    override var cancelledCaller = CancelledCaller.Leaves
    private var first: PendingWrite? = null
    private var count = 0

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        check(this.first == null) { "two gathers in flight" }
        this.first = first
        this.count = count
        val seen = ArrayList<String>(count)
        var w: PendingWrite? = first
        repeat(count) {
            val at = w!!
            seen += at.buffer.peek(at.unsentFrom, at.unsent)
            w = at.nextInBatch
        }
        gathers += seen
        if (cancelledCaller == CancelledCaller.Leaves) writer.gatherCopied()
    }

    override fun takenCancelled() {
        takenCancels++
    }

    val inFlight: Boolean get() = first != null

    /** The kernel took [written] bytes of the gather in flight (all of it by default). */
    fun complete(written: Long = Long.MAX_VALUE) {
        val f = first!!
        first = null
        var all = 0L
        var w: PendingWrite? = f
        repeat(count) {
            val at = w!!
            all += at.unsent
            w = at.nextInBatch
        }
        writer.gatherDone(minOf(written, all))
    }

    fun fail(cause: Throwable) {
        first = null
        writer.gatherFailed(cause)
    }
}

/** A socket with room for everything: each gather is over before [gather] returns. */
private class RoomySink : GatherSink {
    lateinit var writer: PackingWriter
    var gathers = 0

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        gathers++
        var all = 0L
        var w: PendingWrite? = first
        repeat(count) {
            all += w!!.unsent
            w = w!!.nextInBatch
        }
        writer.gatherDone(all)
    }

    override fun takenCancelled() = Unit
}

private fun ReadBuffer.peek(
    from: Int,
    length: Int,
): String {
    val b = StringBuilder()
    for (i in from until from + length) b.append(get(i).toInt().toChar())
    return b.toString()
}

private fun bytes(text: String): ReadBuffer =
    BufferFactory.managed().allocate(text.length.bytes).also { b ->
        text.forEach { b.writeByte(it.code.toByte()) }
        b.resetForRead()
    }

private class Broken : Exception()

private class Finished : Exception()

@OptIn(ExperimentalCoroutinesApi::class)
class PackingWriterTests {
    private val sink = ManualSink()
    private val writer = PackingWriter(sink) { c, r -> c.resumeWith(r) }.also { sink.writer = it }

    @Test
    fun aLoneWriteGoesOutAtOnce() =
        runTest {
            val w = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            assertEquals(listOf(listOf("a")), sink.gathers)
            sink.complete()
            assertEquals(1, w.await())
        }

    @Test
    fun writesQueuedWhileOneIsInFlightGoInOneGatherInOrder() =
        runTest {
            val first = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            val queued = listOf("b", "cc", "d").map { async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes(it)) } }
            assertEquals(1, sink.gathers.size)
            sink.complete()
            assertEquals(listOf("b", "cc", "d"), sink.gathers[1])
            sink.complete()
            assertEquals(1, first.await())
            assertEquals(listOf(1, 2, 1), queued.map { it.await() })
            assertTrue(!sink.inFlight)
            // Idle again: the next write starts at once.
            val next = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("e")) }
            assertEquals(listOf("e"), sink.gathers[2])
            sink.complete()
            next.await()
        }

    @Test
    fun aPartlyWrittenBatchFinishesBeforeAnythingQueuedAfterIt() =
        runTest {
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("x")) }
            val b = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("bbb")) }
            val c = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("cc")) }
            sink.complete()
            assertEquals(listOf("bbb", "cc"), sink.gathers[1])
            val d = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("d")) }
            sink.complete(written = 2) // "bb"
            assertEquals(listOf("b", "cc"), sink.gathers[2])
            assertTrue(!b.isCompleted)
            sink.complete(written = 2) // "b" + "c": b is done, c is not
            runCurrent()
            assertTrue(b.isCompleted)
            assertEquals(listOf("c"), sink.gathers[3])
            sink.complete()
            assertEquals(listOf("d"), sink.gathers[4])
            sink.complete()
            assertEquals(listOf(3, 2, 1), listOf(b, c, d).map { it.await() })
        }

    @Test
    fun aQueuedWriteWhoseCallerIsCancelledIsSkippedAndNeverTouched() =
        runTest {
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            val gone = bytes("gone")
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { writer.write(gone) }
            val kept = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("k")) }
            cancelled.cancel()
            runCurrent()
            sink.complete()
            assertEquals(listOf("k"), sink.gathers[1])
            assertEquals(0, gone.position())
            sink.complete()
            assertEquals(1, kept.await())
            assertEquals(0, sink.takenCancels)
        }

    @Test
    fun aQueuedWriteWhoseCallerIsCancelledIsSkippedBeforeTheCallerRunsAgain() =
        runTest {
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            val gone = bytes("gone")
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { writer.write(gone) }
            val kept = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("k")) }
            cancelled.cancel()
            // No runCurrent: the gather in flight completes before the cancelled caller has run again.
            sink.complete()
            assertEquals(listOf("k"), sink.gathers[1])
            assertEquals(0, gone.position())
            runCurrent()
            sink.complete()
            assertEquals(1, kept.await())
            assertEquals(0, sink.takenCancels)
        }

    @Test
    fun onlyCancelledWritesQueuedLeavesTheWriterIdle() =
        runTest {
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("b")) }
            cancelled.cancel()
            runCurrent()
            sink.complete()
            assertTrue(!sink.inFlight)
            val next = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("c")) }
            assertEquals(listOf("c"), sink.gathers.last())
            sink.complete()
            next.await()
        }

    @Test
    fun aCancelledCallerWhoseBytesAreInFlightLeavesTheWriteToFinishAndEndsNoLink() =
        runTest {
            val w = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            w.cancel()
            runCurrent()
            assertEquals(0, sink.takenCancels, "a cancel ends no link: the message goes out whole")
            sink.complete()
        }

    @Test
    fun aCancelledCallerWhoseGatherReadsItsMemoryLeavesOnlyOnceTheGatherIsOver() =
        runTest {
            sink.cancelledCaller = CancelledCaller.WaitsForTheGather
            val w = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            w.cancel()
            runCurrent()
            assertEquals(1, sink.takenCancels)
            // The gather is held, as the kernel holds an unfinished send: its caller must not be back with its buffer yet.
            assertTrue(!w.isCompleted, "the cancelled caller returned while its gather was still in flight")
            sink.complete()
            runCurrent()
            assertTrue(w.isCancelled && w.isCompleted)
        }

    @Test
    fun aCancelledCallerWhoseGatherFailsLeavesWhenItFails() =
        runTest {
            sink.cancelledCaller = CancelledCaller.WaitsForTheGather
            val w = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            w.cancel()
            runCurrent()
            assertTrue(!w.isCompleted)
            sink.fail(Broken())
            runCurrent()
            assertTrue(w.isCancelled && w.isCompleted)
        }

    @Test
    fun aCancelledCallerWhoseWriteWasStillQueuedDoesNotWaitForTheGatherInFlight() =
        runTest {
            sink.cancelledCaller = CancelledCaller.WaitsForTheGather
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("b")) }
            queued.cancel()
            runCurrent()
            assertTrue(queued.isCompleted && queued.isCancelled, "a queued write's bytes are untouched: its caller has nothing to wait for")
            assertEquals(0, sink.takenCancels)
            sink.complete()
        }

    @Test
    fun aFailedGatherFailsItsWritesTheQueuedOnesAndEveryLaterOne() =
        runTest {
            val a = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("a")) } }
            val b = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("b")) } }
            sink.fail(Broken())
            assertTrue(a.await().exceptionOrNull() is Broken)
            assertTrue(b.await().exceptionOrNull() is Broken)
            assertFailsWith<Broken> { writer.write(bytes("c")) }
            assertEquals(1, sink.gathers.size)
        }

    @Test
    fun closeFailsQueuedWritesAndTheGatherInFlightFailsThroughItsSink() =
        runTest {
            val a = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("a")) } }
            val b = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("b")) } }
            writer.close(Broken())
            assertTrue(b.await().exceptionOrNull() is Broken)
            assertTrue(!a.isCompleted)
            sink.fail(Broken())
            assertTrue(a.await().exceptionOrNull() is Broken)
            assertFailsWith<Broken> { writer.write(bytes("c")) }
        }

    @Test
    fun aGatherThatCompletesAfterCloseStartsNothingMore() =
        runTest {
            val a = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            writer.close(Broken())
            sink.complete()
            assertEquals(1, a.await())
            assertTrue(!sink.inFlight)
            assertEquals(1, sink.gathers.size)
        }

    @Test
    fun oneGatherNamesAtMostIovMaxWrites() =
        runTest {
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("a")) }
            val n = PackingWriter.MAX_BATCH + 6
            val all = List(n) { async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("q")) } }
            sink.complete()
            assertEquals(PackingWriter.MAX_BATCH, sink.gathers[1].size)
            sink.complete()
            assertEquals(6, sink.gathers[2].size)
            sink.complete()
            assertEquals(n, all.sumOf { it.await() })
        }

    @Test
    fun anEmptyWriteIsDoneWithoutTheLink() =
        runTest {
            assertEquals(0, writer.write(bytes("")))
            assertTrue(sink.gathers.isEmpty())
        }

    @Test
    fun whoeverEndsTheStreamWaitsForEveryWriteBefore() =
        runTest {
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("abcd")) }
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("ef")) }
            val end = async(start = CoroutineStart.UNDISPATCHED) { writer.endAfterWrites(Finished()) }
            val after = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("gh")) } }
            sink.complete(2)
            sink.complete()
            runCurrent()
            assertTrue(!end.isCompleted, "a write before it is on its way")
            assertEquals(listOf("ef"), sink.gathers.last(), "a write after it stays out of the gather before it")
            sink.complete()
            end.await()
            assertTrue(after.await().exceptionOrNull() is Finished, "a write after the end may be half out as the stream ends")
            assertTrue(!sink.inFlight)
            writer.endAfterWrites(Finished())
        }

    /** Its caller leaves while it waits: the end is not asked for any more, and the link goes on. */
    @Test
    fun anEndCancelledWhileItWaitsChangesNothing() =
        runTest {
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("ab")) }
            val end = async(start = CoroutineStart.UNDISPATCHED) { writer.endAfterWrites(Finished()) }
            val after = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("cd")) }
            end.cancel()
            runCurrent()
            sink.complete()
            assertEquals(2, write.await())
            sink.complete()
            assertEquals(2, after.await())
        }

    @Test
    fun aMessageOfMoreBuffersThanAGatherTakesIsOneWriteToTheEndAndToOtherWriters() =
        runTest {
            val many = List(PackingWriter.MAX_BATCH * 2) { bytes("a") }
            val message = async(start = CoroutineStart.UNDISPATCHED) { writer.writeGroup(many) }
            val other = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("b")) }
            val end = async(start = CoroutineStart.UNDISPATCHED) { writer.endAfterWrites(Finished()) }
            sink.complete()
            runCurrent()
            assertTrue(!end.isCompleted && !message.isCompleted, "half of the message is not on its way yet")
            assertTrue(sink.gathers.last().all { it == "a" }, "another write went into the message")
            sink.complete()
            assertEquals(many.size, message.await())
            sink.complete()
            other.await()
            end.await()
        }

    @Test
    fun aMessageCancelledAfterItsFirstGatherGoesWholeFromCopies() =
        runTest {
            sink.cancelledCaller = CancelledCaller.WaitsForTheGather
            val many = List(PackingWriter.MAX_BATCH + 2) { bytes("a") }
            val message = async(start = CoroutineStart.UNDISPATCHED) { writer.writeGroup(many) }
            message.cancel()
            runCurrent()
            sink.complete(1)
            runCurrent()
            assertTrue(message.isCompleted, "the caller left")
            sink.complete()
            assertEquals(listOf("a", "a"), sink.gathers.last(), "the rest of the message goes on")
        }

    @Test
    fun aMessageCancelledBeforeItsFirstGatherLeavesNothing() =
        runTest {
            val first = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("x")) }
            val message = async(start = CoroutineStart.UNDISPATCHED) { writer.writeGroup(List(PackingWriter.MAX_BATCH + 2) { bytes("a") }) }
            message.cancel()
            runCurrent()
            sink.complete()
            first.await()
            assertEquals(listOf(listOf("x")), sink.gathers)
            assertTrue(!sink.inFlight)
        }

    /** The caller is gone, and the rest of its message goes on from a copy: that is a write before it too. */
    @Test
    fun whoeverEndsTheStreamWaitsForTheRestOfACancelledWrite() =
        runTest {
            sink.cancelledCaller = CancelledCaller.WaitsForTheGather
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("abcd")) }
            sink.complete(1)
            write.cancel()
            runCurrent()
            sink.complete(0)
            runCurrent()
            assertTrue(write.isCompleted, "the caller left")
            val end = async(start = CoroutineStart.UNDISPATCHED) { writer.endAfterWrites(Finished()) }
            assertTrue(!end.isCompleted, "the rest of the message is on its way")
            assertEquals(listOf("bcd"), sink.gathers.last())
            sink.complete()
            end.await()
            assertTrue(!sink.inFlight)
        }

    @Test
    fun aWaitForTheWritesBeforeEndsWithTheLinkOrItsCaller() =
        runTest {
            val write = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("a")) } }
            val left = async(start = CoroutineStart.UNDISPATCHED) { writer.endAfterWrites(Finished()) }
            left.cancel()
            runCurrent()
            val failed = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.endAfterWrites(Finished()) } }
            sink.fail(Broken())
            assertTrue(write.await().exceptionOrNull() is Broken)
            assertTrue(failed.await().exceptionOrNull() is Broken)
            writer.endAfterWrites(Finished())
        }

    /** What the writer is given may be a part of a message (a TLS record is): a turn, where its caller may be cancelled, never falls into one. */
    @Test
    fun aWriterThatAlwaysFindsRoomNeverSuspendsItsCaller() =
        runTest {
            val sink = RoomySink()
            val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }
            var turns = 0
            val others =
                launch {
                    while (true) {
                        turns++
                        yield()
                    }
                }
            repeat(200) {
                writer.write(bytes("a"))
                writer.writeGroup(listOf(bytes("a"), bytes("b")))
            }
            others.cancel()
            assertEquals(0, turns)
        }
}
