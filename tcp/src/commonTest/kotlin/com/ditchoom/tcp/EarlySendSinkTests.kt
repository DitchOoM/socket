package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.GatherStart
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A platform the test completes by hand, in order: the bytes it was handed are read when [send] runs, as the copy is. */
private class ManualPlatform : CopyingSend {
    lateinit var sink: EarlySendSink
    val sent = mutableListOf<String>()
    var refuse = false

    /** What happens while the platform copies the bytes, before [send] returns. */
    var duringCopy: () -> Unit = {}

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
        duringCopy()
        return true
    }

    /** The platform answers the oldest send. */
    fun complete(cause: Throwable? = null) = sink.completed(cause)
}

private fun bytes(text: String): ReadBuffer =
    BufferFactory.managed().allocate(text.length.bytes).also { b ->
        text.forEach { b.writeByte(it.code.toByte()) }
        b.resetForRead()
    }

private class SendFailed : Exception()

/** `IOV_MAX`: a message of more buffers leaves in several gathers. */
private const val MOST_BUFFERS_IN_A_GATHER = 1024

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
            val failure = TransportException(ClosedFault.Closed)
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

    /** The iOS simulator reports a reset as the connection's failure and answers the send in flight only when the connection is cancelled. */
    @Test
    fun aLinkThatFailsWithoutAnsweringItsSendsEndsTheWriteThatWaitsForOne() =
        runTest {
            val big = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("123456789")) } }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.write(bytes("q")) } }
            assertFalse(big.isCompleted)
            val failure = SendFailed()
            sink.linkFailed(failure)
            testScheduler.runCurrent()
            assertTrue(big.isCompleted, "the write still waits for an answer that may never come")
            assertSame(failure, big.await().exceptionOrNull())
            assertSame(failure, queued.await().exceptionOrNull())
            assertSame(failure, runCatching { writer.write(bytes("later")) }.exceptionOrNull())
            assertEquals(listOf("123456789"), platform.sent)
            assertNull(sink.failure(), "a read first takes what arrived before the link failed")
            assertEquals(9L, sink.bytesInPlatform, "the platform still holds the copy, so it still counts")
            // The cancel answers the send at last: nobody waits for it any more.
            platform.complete(TransportException(ClosedFault.Closed))
            assertEquals(0, sink.sendsOutstanding)
            assertEquals(0L, sink.bytesInPlatform)
        }

    /** The writer has its buffer back once its write ends, so the write may not end while the platform still reads that buffer. */
    @Test
    fun aLinkThatFailsWhileTheBytesAreCopiedEndsTheWriteOnlyAfterTheCopy() =
        runTest {
            var endedDuringCopy = true
            val failure = SendFailed()
            lateinit var write: PendingWrite
            var endings = 0
            write =
                object : PendingWrite() {
                    override val buffer: ReadBuffer = bytes("123456789")

                    override fun written() = error("a failed link wrote it")

                    override fun failed(cause: Throwable) {
                        assertSame(failure, cause)
                        endings++
                    }
                }
            platform.duringCopy = {
                sink.linkFailed(failure)
                endedDuringCopy = endings > 0
            }
            write.arm()
            writer.enter(write, GatherStart.Now)
            assertFalse(endedDuringCopy, "the write ended while its bytes were being copied")
            assertEquals(1, endings)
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
            val failure = TransportException(ClosedFault.Closed)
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
            assertTrue(
                (write.await().exceptionOrNull() as? com.ditchoom.transport.TransportException)?.failure is com.ditchoom.transport.IoFault,
            )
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

    @Test
    fun whenSentIsCompleteAtOnceWhenNothingIsInFlight() =
        runTest {
            assertTrue(sink.whenSent().isCompleted)
        }

    @Test
    fun whenSentCompletesWhenThePlatformAnswersTheSendsInFlight() =
        runTest {
            writer.writeNow(bytes("a"))
            val sent = sink.whenSent()
            assertFalse(sent.isCompleted, "a send is still in the platform")
            platform.complete()
            assertTrue(sent.isCompleted)
        }

    @Test
    fun whenSentCompletesWhenTheConnectionFailsTheSends() =
        runTest {
            writer.writeNow(bytes("a"))
            val sent = sink.whenSent()
            platform.complete(TransportException(ClosedFault.Closed))
            assertTrue(sent.isCompleted)
            assertEquals(0, sink.sendsOutstanding)
        }

    /** A message longer than one gather, its first gather in the platform. */
    private fun kotlinx.coroutines.CoroutineScope.messageOfTwoGathers() =
        async(start = CoroutineStart.UNDISPATCHED) {
            // swallowed-cause-ok: the test reads the Result
            runCatching { writer.writeGroup(List(MOST_BUFFERS_IN_A_GATHER + 1) { bytes("m") }) }
        }

    @Test
    fun aCloseWaitsForEveryGatherOfItsLastMessage() =
        runTest {
            val message = messageOfTwoGathers()
            val owed = sink.allSent(TransportException(ClosedFault.Closed))
            platform.complete()
            assertEquals(2, platform.sent.size)
            assertFalse(owed.isCompleted, "the message's last gather is still in the platform")
            platform.complete()
            assertTrue(owed.isCompleted && !owed.isCancelled, "the message is out whole")
            assertTrue(message.await().isSuccess)
        }

    /** An abort beside a close: between its two steps the platform answers the first gather, and the rest never goes. */
    @Test
    fun aMessageCutUnderACloseIsNotAllSent() =
        runTest {
            val message = messageOfTwoGathers()
            val owed = sink.allSent(TransportException(ClosedFault.Closed))
            sink.end(TransportException(ClosedFault.Closed))
            platform.complete()
            assertTrue(message.await().isFailure)
            assertEquals(1, platform.sent.size)
            assertTrue(owed.isCancelled, "the close may end our direction after a part of a message")
        }

    @Test
    fun aMessageWhoseRestThePlatformCouldNotTakeIsNotAllSent() =
        runTest {
            val message = messageOfTwoGathers()
            val owed = sink.allSent(TransportException(ClosedFault.Closed))
            platform.refuse = true
            platform.complete()
            assertTrue(message.await().isFailure)
            assertTrue(owed.isCancelled, "the close may end our direction after a part of a message")
        }
}
