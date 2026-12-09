package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.getOrElse
import com.ditchoom.socket.DecodeRejected
import com.ditchoom.socket.Lent
import com.ditchoom.socket.LentAfterScope
import com.ditchoom.socket.ReadInProgress
import com.ditchoom.socket.TextCodec
import com.ditchoom.socket.bytesOf
import com.ditchoom.socket.framed
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.send
import com.ditchoom.socket.quic.trySend
import com.ditchoom.socket.read
import com.ditchoom.socket.readEach
import com.ditchoom.socket.receive
import com.ditchoom.socket.receiveEach
import com.ditchoom.socket.send
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
            assertEquals("ab", near.receive.read(atLeast = 6) { it.readString(2) }.getOrElse { throw AssertionError("$it") })
            assertEquals("cdef", near.receive.read { it.readString(it.remaining) }.getOrElse { throw AssertionError("$it") })
            repeat(2) { assertSame<Failure>(End.PeerFinished, near.receive.read { it.skip() }.failed()) }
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
            val cut = assertIs<End.Truncated>(near.receive.receiveEach(TextCodec) { _: String -> })
            assertSays(cut, near.receive.text().failed())
        }

    @Test
    fun aMessageOverItsLimitEndsTheReadsAndStopsThePeer() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put(framed("x".repeat(40)))
            val over = near.receive.receive(TextCodec, 16) { text: String -> text }.failed()
            assertEquals(Limit.MessageBytes, assertIs<End.Overrun>(over).which)
            assertSame(over, near.receive.read { it.skip() }.failed())
            assertIs<End.PeerReset>(far.send.untilFailed())
        }

    @Test
    fun aMessageLargerThanTheStreamsWindowIsReceived() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            val sending = launch { far.send.send(big(BIG), SendEnd.Finish) }
            val size = near.receive.read(ReadPolicy.UntilClosed, BIG) { it.remaining.also { _ -> it.skip() } }
            assertEquals(BIG, size.getOrElse { throw AssertionError("$it") })
            sending.join()
        }

    @Test
    fun bytesNobodyUsesEndTheReadsOnceTheMostIsKept() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            val sending = async { far.send.send(big(BIG * 4), SendEnd.Finish) }
            val end = near.receive.readEach { }
            assertEquals(Limit.HeldBytes, assertIs<End.Overrun>(end).which)
            assertIs<End.PeerReset>(sending.await().failed())
        }

    @Test
    fun bytesNobodyUsesEndTheReadsAtTheBoundTheConnectionWasConfiguredWith() =
        bothEnds(maxFrameBytes = BOUND) { ends ->
            val (near, far) = ends.stream()
            assertEquals(BOUND, near.receive.maxFrameBytes)
            val sending = async { far.send.send(big(BIG * 4), SendEnd.Finish) }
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
            near.receive.read { kept += it }
            assertFailsWith<LentAfterScope> { kept.single().remaining }
        }

    @Test
    fun aReadInsideAReadsBlockIsRefused() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put("abc")
            assertFailsWith<ReadInProgress> { near.receive.read { near.receive.read { } } }
            assertEquals("abc", near.receive.read { it.readString(it.remaining) }.getOrElse { throw AssertionError("$it") })
        }

    @Test
    fun theLastBytesAndTheFinishArriveTogether() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.send("bye", TextCodec, SendEnd.Finish).getOrElse { throw AssertionError("$it") }
            assertEquals("bye", near.receive.text().getOrElse { throw AssertionError("$it") })
            assertSame<Failure>(End.PeerFinished, near.receive.text().failed())
            assertSame<Failure>(End.WeFinished, far.send.send(bytesOf("late")).failed())
        }

    @Test
    fun aWaitingReadMeetsThePeersFinish() = endsARead({ it.far.send.finish() }) { assertSame(End.PeerFinished, it) }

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
        val near: com.ditchoom.socket.quic.QuicStream,
        val far: com.ditchoom.socket.quic.QuicStream,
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
                        if (kind == 1) near.receive.text() else near.receive.read { it.skip() }
                    }
                event(At(ends, near, far))
                val first = read.await().failed()
                check(first)
                assertSays(first, near.receive.read { it.skip() }.failed())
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
        val first = async(start = CoroutineStart.UNDISPATCHED) { near.send.untilFailed() }
        val behind = async(start = CoroutineStart.UNDISPATCHED) { near.send.untilFailed() }
        delay(SETTLE)
        event(At(ends, near, far))
        check(first.await())
        check(behind.await())
    }

    @Test
    fun aReadsDeadlineOrCancelLosesNoBytes() =
        bothEnds { ends ->
            val (near, far) = ends.stream()
            far.send.put("abc")
            assertIs<DeadlinePassed>(near.receive.read(ReadPolicy.Bounded(SETTLE), atLeast = 4) { it.skip() }.failed())
            launch(start = CoroutineStart.UNDISPATCHED) { near.receive.read(atLeast = 4) { it.skip() } }.cancelAndJoin()
            launch(start = CoroutineStart.UNDISPATCHED) { near.receive.receive(TextCodec) { _: String -> } }.cancelAndJoin()
            far.send.put("d")
            assertEquals("abcd", near.receive.read(atLeast = 4) { it.readString(4) }.getOrElse { throw AssertionError("$it") })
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
                        ) { near.send.send("$who:${"x".repeat(who * 100)}", TextCodec).getOrElse { throw AssertionError("$it") } }
                    }
                }
            val finishing =
                launch {
                    senders.forEach { it.join() }
                    near.send.finish()
                }
            val seen = IntArray(SENDERS)
            val end =
                far.receive.receiveEach(TextCodec) { text: String ->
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
            val ahead = launch(start = CoroutineStart.UNDISPATCHED) { near.send.untilFailed(WritePolicy.UntilClosed) }
            delay(SETTLE)
            assertSays(DeadlinePassed(0), near.send.send(bytesOf("x"), WritePolicy.Bounded(SETTLE)).failed())
            launch(start = CoroutineStart.UNDISPATCHED) { near.send.send(bytesOf("x")) }.cancelAndJoin()
            assertSays(Busy(BusyKind.Sender), near.send.trySend(bytesOf("x")).failed())
            far.receive.stop(CODE)
            ahead.join()
            assertSays(End.PeerReset(CODE), near.send.send(bytesOf("x")).failed())
        }

    /** Failures have no equality of their own; what one says has its every part. */
    private fun assertSays(
        expected: Failure,
        got: Failure,
    ) = assertEquals(expected.toString(), got.toString())

    private suspend fun QuicReceiveStream.text() = receive(TextCodec) { text: String -> text }

    private suspend fun QuicSendStream.put(
        text: String,
        end: SendEnd = SendEnd.More,
    ) = send(bytesOf(text), end).getOrElse { throw AssertionError("not sent: $it") }

    /** Sends until it cannot: the peer reads nothing, so it waits. */
    private suspend fun QuicSendStream.untilFailed(policy: WritePolicy = WritePolicy.UntilClosed): Failure {
        while (true) send(big(CHUNK), policy).fold({ }, { return it })
    }

    private fun big(size: Int): PlatformBuffer =
        BufferFactory.network().allocate(size).also {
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
