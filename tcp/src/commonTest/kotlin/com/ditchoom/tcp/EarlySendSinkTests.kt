package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.io.NotNow
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.io.PendingWrite
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A platform the test completes by hand, in order: the bytes it was handed are read when [send] runs, as the copy is. */
private class ManualPlatform : CopyingSend {
    lateinit var sink: EarlySendSink
    val sent = mutableListOf<String>()
    var refuse = false

    override fun send(
        first: PendingWrite,
        count: Int,
        total: Long,
    ): Boolean {
        if (refuse) return false
        val text = StringBuilder()
        var w = first
        for (i in 0 until count) {
            for (at in w.unsentFrom until w.unsentFrom + w.unsent) {
                text.append(
                    w.buffer
                        .get(at)
                        .toInt()
                        .toChar(),
                )
            }
            if (i + 1 < count) w = w.nextInBatch!!
        }
        assertEquals(total.toInt(), text.length)
        sent += text.toString()
        return true
    }

    /** The platform answers the oldest send. */
    fun complete(cause: Throwable? = null) = sink.completed(cause)
}

private fun bytes(text: String): ReadBuffer =
    BufferFactory.managed().allocate(text.length).also { b ->
        text.forEach { b.writeByte(it.code.toByte()) }
        b.resetForRead()
    }

private class SendFailed : Exception()

class EarlySendSinkTests {
    private val platform = ManualPlatform()
    private val sink = EarlySendSink(platform, maxEarlySends = 2, maxEarlyBytes = 8).also { platform.sink = it }
    private val writer = PackingWriter(sink) { c, r -> c.resumeWith(r) }.also { sink.writer = it }

    @Test
    fun aWriteIsOverOnceThePlatformHasTakenItsBytesNotWhenItCompletesTheSend() =
        runTest {
            val now = writer.writeNow(bytes("abc"))
            assertSame(Unit, now, "taken with no suspension")
            assertEquals(listOf("abc"), platform.sent)
            assertEquals(1, sink.sendsOutstanding, "the send is still in the platform")
            platform.complete()
            assertEquals(0, sink.sendsOutstanding)
        }

    @Test
    fun aSuspendingWriteReturnsBeforeThePlatformCompletes() =
        runTest {
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("abcd")) }
            assertTrue(write.isCompleted, "write waited for the platform's completion")
            assertEquals(4, write.await())
        }

    @Test
    fun aSendThatFailsAfterItsWriteReturnedIsTheNextWritesFailure() =
        runTest {
            assertSame(Unit, writer.writeNow(bytes("abc")))
            val failure = SocketClosedException.General("reset")
            platform.complete(failure)
            assertSame(failure, sink.failure())
            // The next write is refused with that failure, with no send started.
            val next = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("def")) } }
            assertSame(failure, next.await().exceptionOrNull())
            assertEquals(listOf("abc"), platform.sent)
            assertTrue(writer.writeNow(bytes("x")) === NotNow, "a closed writer takes nothing at once")
        }

    @Test
    fun noFailureIsRecordedWhileSendsSucceed() =
        runTest {
            writer.writeNow(bytes("abc"))
            platform.complete()
            assertNull(sink.failure())
        }

    @Test
    fun thePastTheEarlyCountThePlatformsCompletionFreesTheWriter() =
        runTest {
            // Two early sends fill the bound; the third write is late: it waits for the platform.
            assertSame(Unit, writer.writeNow(bytes("a")))
            assertSame(Unit, writer.writeNow(bytes("b")))
            assertEquals(2, sink.sendsOutstanding)
            val third = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("c")) }
            assertFalse(third.isCompleted, "a third send past the bound must wait for room")
            assertEquals(listOf("a", "b", "c"), platform.sent)
            val fourth = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("d")) }
            assertEquals(listOf("a", "b", "c"), platform.sent, "nothing starts while the late gather is in flight")
            platform.complete()
            platform.complete()
            assertFalse(third.isCompleted, "the late gather ends with ITS completion, after every earlier one")
            platform.complete()
            assertEquals(1, third.await())
            // What queued behind it left as one gather, early again.
            assertEquals(listOf("a", "b", "c", "d"), platform.sent)
            assertEquals(1, fourth.await())
        }

    @Test
    fun aGatherPastTheEarlyBytesWaitsForTheCompletionToo() =
        runTest {
            val big = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("123456789")) }
            assertFalse(big.isCompleted, "9 bytes pass the 8-byte early bound")
            platform.complete()
            assertEquals(9, big.await())
        }

    @Test
    fun aLateGathersFailureFailsItsWritersWithTheSendsFailure() =
        runTest {
            val big = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("123456789")) } }
            val failure = SocketClosedException.General("reset")
            platform.complete(failure)
            assertSame(failure, big.await().exceptionOrNull())
            assertSame(failure, sink.failure())
        }

    @Test
    fun anEarlyCompletionNeverEndsALateGatherThatStartedAfterIt() =
        runTest {
            writer.writeNow(bytes("a"))
            writer.writeNow(bytes("b"))
            val late = async(start = CoroutineStart.UNDISPATCHED) { writer.write(bytes("c")) }
            // The first early send completes: two are still outstanding, so the late one is not over.
            platform.complete()
            yield()
            assertFalse(late.isCompleted)
            platform.complete()
            yield()
            assertFalse(late.isCompleted)
            platform.complete()
            yield()
            assertTrue(late.isCompleted)
        }

    @Test
    fun aSendThePlatformCouldNotStartFailsTheWrite() =
        runTest {
            platform.refuse = true
            val write = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("abc")) } }
            assertTrue(write.await().exceptionOrNull() is com.ditchoom.transport.SocketIOException)
            assertEquals(0, sink.sendsOutstanding)
        }

    @Test
    fun aCloseWaitsForTheSendsInFlightAndNoLongerThanTheLastOne() =
        runTest {
            assertTrue(sink.whenSent().isCompleted, "nothing in flight: nothing to wait for")
            writer.writeNow(bytes("a"))
            writer.writeNow(bytes("b"))
            val sent = sink.whenSent()
            assertFalse(sent.isCompleted)
            platform.complete()
            assertFalse(sent.isCompleted, "one send is still in the platform")
            platform.complete()
            assertTrue(sent.isCompleted)
        }

    private class FakeTimer : DeadlineTimer {
        val armed = mutableListOf<Runnable>()
        var armedFor = -1L

        override fun arm(
            delayNanos: Long,
            action: Runnable,
        ): DisposableHandle {
            armedFor = delayNanos
            armed += action
            return DisposableHandle { }
        }
    }

    @Test
    fun aCloseUnderABoundedPolicyWaitsUpToItsDeadlineThenGivesUp() =
        runTest {
            writer.writeNow(bytes("a"))
            val timer = FakeTimer()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { sink.awaitSent(3.seconds, timer) }
            assertEquals(3_000_000_000L, timer.armedFor)
            assertFalse(closing.isCompleted, "a send is still in the platform")
            timer.armed[0].run()
            closing.await()
            assertEquals(1, sink.sendsOutstanding, "the deadline gave up the wait, the send is still the platform's")
        }

    @Test
    fun aCloseUnderABoundedPolicyEndsAtOnceWhenTheSendsAreSent() =
        runTest {
            writer.writeNow(bytes("a"))
            val timer = FakeTimer()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { sink.awaitSent(3.seconds, timer) }
            platform.complete()
            closing.await()
        }

    @Test
    fun aCloseUnderAnUnboundedPolicyWaitsForTheConnectionToFailTheSend() =
        runTest {
            writer.writeNow(bytes("a"))
            val timer = FakeTimer()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { sink.awaitSent(Duration.INFINITE, timer) }
            assertTrue(timer.armed.isEmpty(), "an unbounded wait arms nothing")
            yield()
            assertFalse(closing.isCompleted, "no bound: it waits")
            platform.complete(SocketClosedException.General("reset"))
            closing.await()
            assertEquals(0, sink.sendsOutstanding)
        }

    @Test
    fun theCallersCancellationEndsACloseWaitAtOnce() =
        runTest {
            writer.writeNow(bytes("a"))
            val closing = async(start = CoroutineStart.UNDISPATCHED) { sink.awaitSent(Duration.INFINITE, FakeTimer()) }
            closing.cancel()
            yield()
            assertTrue(closing.isCancelled)
            assertEquals(1, sink.sendsOutstanding)
        }
}
