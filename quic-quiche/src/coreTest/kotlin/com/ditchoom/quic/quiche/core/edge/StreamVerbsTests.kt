package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.io.DecodeRejected
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.ReadInProgress
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.send
import com.ditchoom.quic.trySend
import com.ditchoom.quic.write
import com.ditchoom.transport.TextCodec
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.framed
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

/** The byte verbs on QUIC streams over loopback, against everything that can end a stream. */
class StreamVerbsTests {
    @Test
    fun unreadBytesAreTheNextReads() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put("abcdef", SendEnd.Finish)
            assertEquals("ab", near.receive.read(atLeast = 6) { readString(2) }.getOrElse { throw AssertionError("$it") })
            assertEquals("cdef", near.receive.read { readString(remaining) }.getOrElse { throw AssertionError("$it") })
            repeat(2) { assertSame<Failure>(End.PeerFinished, near.receive.read { skip() }.failed()) }
        }

    @Test
    fun aMessageItsDecoderRejectsIsSkippedAndTheNextIsReceived() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put(framed("a") + framed(TextCodec.REFUSED) + framed("b"), SendEnd.Finish)
            assertEquals("a", near.receive.text().getOrElse { throw AssertionError("$it") })
            assertIs<DecodeRejected>(near.receive.text().failed())
            assertEquals("b", near.receive.text().getOrElse { throw AssertionError("$it") })
            assertSame<Failure>(End.PeerFinished, near.receive.text().failed())
        }

    @Test
    fun aMessageCutByTheEndIsTruncated() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put(framed("abc").dropLast(1), SendEnd.Finish)
            val cut = assertIs<End.Truncated>(near.receive.readEach(TextCodec) { _: String -> })
            assertSays(cut, near.receive.text().failed())
        }

    @Test
    fun aMessageOverItsLimitEndsTheReadsAndStopsThePeer() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put(framed("x".repeat(40)))
            val over = near.receive.read(TextCodec, 16.bytes) { text: String -> text }.failed()
            assertEquals(Limit.MessageBytes, assertIs<End.Overrun>(over).which)
            assertSame(over, near.receive.read { skip() }.failed())
            assertIs<End.PeerReset>(far.send.untilFailed())
        }

    @Test
    fun aMessageLargerThanTheStreamsWindowIsReceived() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            val sending = launch { far.send.write(big(BIG), SendEnd.Finish) }
            val size = near.receive.read(Deadline.UntilClosed, BIG) { remaining.also { _ -> skip() } }
            assertEquals(BIG, size.getOrElse { throw AssertionError("$it") })
            sending.join()
        }

    @Test
    fun bytesNobodyUsesEndTheReadsOnceTheMostIsKept() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            val sending = async { far.send.write(big(BIG * 4), SendEnd.Finish) }
            val end = near.receive.readEach { }
            assertEquals(Limit.HeldBytes, assertIs<End.Overrun>(end).which)
            assertIs<End.PeerReset>(sending.await().failed())
        }

    @Test
    fun bytesNobodyUsesEndTheReadsAtTheBoundTheConnectionWasConfiguredWith() =
        bothEnds(maxFrameBytes = BOUND.bytes) { ends ->
            val (near, far) = ends.stream()
            assertEquals(BOUND.bytes, near.receive.maxFrameBytes)
            val sending = async { far.send.write(big(BIG * 4), SendEnd.Finish) }
            val end = assertIs<End.Overrun>(near.receive.readEach { })
            assertEquals(Limit.HeldBytes, end.which)
            assertEquals(BOUND.toLong(), end.bound)
            assertIs<End.PeerReset>(sending.await().failed())
        }

    @Test
    fun theLentBytesAreOverWithTheirBlock() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put("abc")
            val kept = mutableListOf<Lent>()
            near.receive.read { kept += this }
            assertFailsWith<LentAfterScope> { kept.single().remaining }
        }

    @Test
    fun aReadInsideAReadsBlockIsRefused() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put("abc")
            assertFailsWith<ReadInProgress> { near.receive.read { near.receive.read { } } }
            assertEquals("abc", near.receive.read { readString(remaining) }.getOrElse { throw AssertionError("$it") })
        }

    @Test
    fun theLastBytesAndTheFinishArriveTogether() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.write("bye", TextCodec, SendEnd.Finish).getOrElse { throw AssertionError("$it") }
            assertEquals("bye", near.receive.text().getOrElse { throw AssertionError("$it") })
            assertSame<Failure>(End.PeerFinished, near.receive.text().failed())
            assertSame<Failure>(End.WeFinished, far.send.write(bytesOf("late")).failed())
        }

    @Test
    fun aWaitingReadMeetsThePeersFinish() = endsARead({ it.far.send.closeWrite() }) { assertSame(End.PeerFinished, it) }

    @Test
    fun aWaitingReadMeetsThePeersReset() = endsARead({ it.far.send.reset(CODE) }) { assertSays(End.PeerReset(CODE), it) }

    @Test
    fun aWaitingReadMeetsOurStop() = endsARead({ it.near.receive.stop(CODE) }) { assertSays(End.WeReset(CODE), it) }

    @Test
    fun aWaitingReadMeetsThePeersClose() = endsARead({ it.ends.server.close() }) { assertIs<End.PeerClosed>(it) }

    @Test
    fun aWaitingReadMeetsOurClose() = endsARead({ it.ends.client.close() }) { assertIs<End.WeClosed>(it) }

    private class At(
        val ends: BothEnds,
        val near: com.ditchoom.quic.QuicStream,
        val far: com.ditchoom.quic.QuicStream,
    )

    /** [event] meets a read, then a receive, then a read that is not waiting yet; each answers the same end, and goes on to. */
    private fun endsARead(
        event: suspend (At) -> Unit,
        check: (Failure) -> Unit,
    ) {
        for (kind in 0..2) {
            bothEnds { ends ->
                val (near, far) = ends.stream()
                val read =
                    async(start = if (kind == 2) CoroutineStart.LAZY else CoroutineStart.UNDISPATCHED) {
                        if (kind == 1) near.receive.text() else near.receive.read { skip() }
                    }
                event(At(ends, near, far))
                val first = read.await().failed()
                check(first)
                assertSays(first, near.receive.read { skip() }.failed())
                assertSays(first, near.receive.text().failed())
            }
        }
    }

    @Test
    fun aWaitingSendMeetsThePeersStop() = endsASend({ it.far.receive.stop(CODE) }) { assertSays(End.PeerReset(CODE), it) }

    @Test
    fun aWaitingSendMeetsOurReset() = endsASend({ it.near.send.reset(CODE) }) { assertSays(End.WeReset(CODE), it) }

    @Test
    fun aWaitingSendMeetsThePeersClose() = endsASend({ it.ends.server.close() }) { assertIs<End.PeerClosed>(it) }

    @Test
    fun aWaitingSendMeetsOurClose() = endsASend({ it.ends.client.close() }) { assertIs<End.WeClosed>(it) }

    /** [event] meets a send that waits for room and one that waits behind it. */
    private fun endsASend(
        event: suspend (At) -> Unit,
        check: (Failure) -> Unit,
    ) = bothEnds { ends ->
        val (near, far) = ends.stream()
        // Each write is more than the stream can ever take with nobody reading: the first holds the sender from its call on, the second
        // stands in line behind it. Both are waiting when their launch returns, so nothing is timed.
        val first = async(start = CoroutineStart.UNDISPATCHED) { near.send.oneWriteThatWaits() }
        val behind = async(start = CoroutineStart.UNDISPATCHED) { near.send.oneWriteThatWaits() }
        event(At(ends, near, far))
        check(first.await())
        check(behind.await())
    }

    @Test
    fun aReadsDeadlineOrCancelLosesNoBytes() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put("abc")
            assertIs<DeadlinePassed>(near.receive.read(Deadline.Within(SETTLE), atLeast = 4) { skip() }.failed())
            launch(start = CoroutineStart.UNDISPATCHED) { near.receive.read(atLeast = 4) { skip() } }.cancelAndJoin()
            launch(start = CoroutineStart.UNDISPATCHED) { near.receive.read(TextCodec) { _: String -> } }.cancelAndJoin()
            far.send.put("d")
            assertEquals("abcd", near.receive.read(atLeast = 4) { readString(4) }.getOrElse { throw AssertionError("$it") })
        }

    @Test
    fun sendsOfManyCoroutinesAreEachWhole() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            val senders =
                List(SENDERS) { who ->
                    launch(kotlinx.coroutines.Dispatchers.Default) {
                        repeat(
                            EACH,
                        ) { near.send.write("$who:${"x".repeat(who * 100)}", TextCodec).getOrElse { throw AssertionError("$it") } }
                    }
                }
            val finishing =
                launch {
                    senders.forEach { it.join() }
                    near.send.closeWrite()
                }
            val seen = IntArray(SENDERS)
            val end =
                far.receive.readEach(TextCodec) { text: String ->
                    val who = text.substringBefore(':').toInt()
                    assertEquals("$who:${"x".repeat(who * 100)}", text)
                    seen[who]++
                }
            finishing.join()
            assertSame(End.PeerFinished, end)
            assertEquals(List(SENDERS) { EACH }, seen.toList())
        }

    @Test
    fun aSendWhoseTurnNeverComesIsCutByItsDeadlineOrItsCancel() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            // One write of more than the stream can ever take with nobody reading holds the sender from its call on, so it is waiting
            // when the launch returns; the deadline below expires for certain, since nothing can end that write but the stop further down.
            val ahead = launch(start = CoroutineStart.UNDISPATCHED) { near.send.oneWriteThatWaits() }
            assertSays(DeadlinePassed(0), near.send.write(bytesOf("x"), Deadline.Within(SETTLE)).failed())
            launch(start = CoroutineStart.UNDISPATCHED) { near.send.write(bytesOf("x")) }.cancelAndJoin()
            assertSays(Busy(BusyKind.Sender), near.send.trySend(bytesOf("x")).failed())
            far.receive.stop(CODE)
            ahead.join()
            assertSays(End.PeerReset(CODE), near.send.write(bytesOf("x")).failed())
        }

    /** Failures have no equality of their own; what one says has its every part. */
    private fun assertSays(
        expected: Failure,
        got: Failure,
    ) = assertEquals(expected.toString(), got.toString())

    private suspend fun QuicReceiveStream.text() = read(TextCodec) { text: String -> text }

    private suspend fun QuicSendStream.put(
        text: String,
        end: SendEnd = SendEnd.More,
    ) = write(bytesOf(text), end).getOrElse { throw AssertionError("not sent: $it") }

    /** Sends until it cannot: the peer reads nothing, so it waits. */
    private suspend fun QuicSendStream.untilFailed(policy: Deadline = Deadline.UntilClosed): Failure {
        while (true) {
            val chunk = big(CHUNK)
            try {
                write(chunk, policy).fold({ }, { return it })
            } finally {
                // A write borrows the buffer it is given: the sender copies what it keeps, and the caller gives the run back.
                chunk.freeNativeMemory()
            }
        }
    }

    /** One write of more than the outbox and the peer's window hold, with nobody reading: it waits for room until something ends the stream. */
    private suspend fun QuicSendStream.oneWriteThatWaits(): Failure {
        val chunk = big(BIG * 4)
        try {
            return write(chunk, Deadline.UntilClosed).failed()
        } finally {
            chunk.freeNativeMemory()
        }
    }

    private fun big(size: Int): PlatformBuffer =
        BufferPool.io.allocate(size.bytes).also {
            it.position(size)
            it.resetForRead()
        }

    private companion object {
        val CODE: QuicAppErrorCode = QuicAppErrorCode(77)
        val SETTLE = 100.milliseconds
        const val BIG = 2 shl 20
        const val BOUND = 1 shl 20
        const val CHUNK = 64 shl 10
        const val SENDERS = 6
        const val EACH = 50
    }
}
