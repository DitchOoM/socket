package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.WriteResult
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The takeback a cancelled caller hands the connection is forced to arrive at the moments that matter, on a real core
 * client and server on virtual time: after the operation answered and before its caller took the answer, and long after,
 * while the same work runs the next operation. A cancellation that lost the race to the answer changes nothing, and
 * never reaches the operation that follows.
 */
class HandedWorkTakebackVirtualTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aWriteCancelledAfterItAnsweredStaysWrittenAndALateTakebackNeverReachesTheNextWrite() =
        VirtualPair.with(options) { pair ->
            val client = pair.client.connection
            val stream = client.openStream()
            val first = write(pair, client.newWriteOp(stream.streamId, Reuse.Again), stream)
            val firstTurn = first.turn()

            // The cancellation reaches the connection after the answer landed and before the caller took it.
            first.withdraw(firstTurn)
            pair.runFor(pair.oneWay)
            assertEquals(WriteAnswer.Written, first.settled(), "an answered write is not cancelled by a cancellation that came later")
            first.finished()

            // The same work runs the next write; the takeback of the first reaches the connection while it is out.
            val buffer = oneByte()
            assertEquals(Owned.Got, first.claim(), "an op whose answer was taken is idle")
            val second = client.submittedBytes(first, stream.streamId, buffer, addressOf(buffer), WriteEnd.More, 1.hours)
            assertSame(first, second, "the stream's one write op runs its next write")
            assertEquals(Owned.Busy, first.claim(), "an op with a write out is not given to another caller")
            second.withdraw(firstTurn)
            pair.runFor(pair.oneWay)
            assertEquals(WriteAnswer.Written, second.settled(), "a takeback of the write before never reaches this one")
            second.finished()
            buffer.freeIfNeeded()
        }

    @Test
    fun aReadCancelledAfterItAnsweredStillHasItsBytesAndALateTakebackNeverReachesTheNextRead() =
        VirtualPair.with(options) { pair ->
            val client = pair.client.connection
            val stream = client.openStream()
            write(pair, client.newWriteOp(stream.streamId, Reuse.Again), stream).also {
                it.settled()
                it.finished()
            }
            val server = serverSideOf(pair)
            val reads = StreamReads()
            val context = currentCoroutineContext()

            // The half's first two reads run on work made for each alone; its third is the kept work this test is about.
            repeat(2) {
                server.write(1)
                val warm = client.reading(stream.streamId, 1.hours, reads, context)
                pair.runUntil { !warm.hand.isOpen() }
                assertIs<ReadAnswer.Data>(warm.taken()).buffer.freeIfNeeded()
            }

            server.write(1)
            val first = client.reading(stream.streamId, 1.hours, reads, context)
            pair.runUntil { !first.hand.isOpen() }
            val firstTurn = first.turn()
            // The cancellation reaches the connection after the answer landed and before the caller took it.
            first.cancelled(firstTurn)
            pair.runFor(pair.oneWay)
            val data = assertIs<ReadAnswer.Data>(first.taken(), "an answered read keeps its bytes against a cancellation that came later")
            data.buffer.freeIfNeeded()

            // The same work runs the next read, which finds nothing and waits; the takeback of the first reaches it there.
            val second = client.reading(stream.streamId, 1.hours, reads, context)
            assertSame(first, second, "the stream's one read op runs its next read")
            pair.runFor(pair.oneWay * 2)
            assertTrue(second.hand.isOpen(), "the second read waits for bytes")
            second.cancelled(firstTurn)
            pair.runFor(pair.oneWay * 2)
            assertTrue(second.hand.isOpen(), "a takeback of the read before leaves this one waiting")

            server.write(1)
            pair.runUntil { !second.hand.isOpen() }
            val later = assertIs<ReadAnswer.Data>(second.taken(), "the second read got its own bytes")
            later.buffer.freeIfNeeded()
        }

    @Test
    fun aHalfRunsItsFirstTwoWritesOnWorkMadeForEachAloneAndKeepsTheWorkOfItsThirdForEveryLaterWrite() =
        VirtualPair.with(options) { pair ->
            val send =
                opened(pair) {
                    pair.client.connection.halves
                        .openSendOnly()
                }
            assertSame(OpSlot.Fresh, send.kept(), "a half that ran nothing keeps nothing")

            sent(pair, send)
            assertSame(OpSlot.FirstGone, send.kept(), "the first write's work was made for it alone and is not kept")
            sent(pair, send)
            assertSame(OpSlot.SecondGone, send.kept(), "nor is the second's: a half that writes twice pays nothing for keeping")
            sent(pair, send)
            val kept = assertIs<OpSlot.Kept<WriteOp>>(send.kept(), "the third write's work is kept").work
            repeat(3) { sent(pair, send) }
            assertSame(kept, assertIs<OpSlot.Kept<WriteOp>>(send.kept()).work, "every later write runs on the kept work")
        }

    @Test
    fun aFirstWriteOfACancelledCallerUsesUpTheFirstOperationAndTheThirdKeepsItsWork() =
        VirtualPair.with(options) { pair ->
            val send =
                opened(pair) {
                    pair.client.connection.halves
                        .openSendOnly()
                }
            // The write runs on the connection with its caller already cancelled: the connection answers it Cancelled.
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().cancel()
                    send.writeAndFree(oneByte(), 1.hours)
                }
            pair.runUntil { first.isCompleted }
            assertTrue(first.isCancelled)
            assertSame(OpSlot.FirstGone, send.kept(), "a cancelled first write used up the first operation")

            val wrote = sent(pair, send)
            assertSame(OpSlot.SecondGone, send.kept())
            assertEquals(1, assertIs<WriteResult.Wrote>(wrote).count, "the next write wrote")
            sent(pair, send)
            val kept = assertIs<OpSlot.Kept<WriteOp>>(send.kept(), "the write after it keeps its work").work
            sent(pair, send)
            assertSame(kept, assertIs<OpSlot.Kept<WriteOp>>(send.kept()).work)
        }

    @Test
    fun aTakebackOfAWriteRunOnceThatCameAfterItsAnswerChangesNothing() =
        VirtualPair.with(options) { pair ->
            val client = pair.client.connection
            val stream = client.openStream()
            val once = write(pair, client.newWriteOp(stream.streamId, Reuse.Once), stream)
            once.withdraw(once.turn())
            pair.runFor(pair.oneWay)
            assertEquals(WriteAnswer.Written, once.settled(), "an answered write is not cancelled by a cancellation that came later")
            once.finished()
            assertEquals(Owned.Busy, once.claim(), "work run once is never given to another caller")
        }

    @Test
    fun aCallerThatReachesAHalfWhileTheKeptWorkIsOutGetsWorkOfItsOwnAndTheKeptWorkIsGivenOnceItIsIdle() =
        VirtualPair.with(options) { pair ->
            val send =
                opened(pair) {
                    pair.client.connection.halves
                        .openSendOnly()
                }
            sent(pair, send)
            sent(pair, send)
            assertSame(OpSlot.SecondGone, send.kept())

            // A write runs the half's third operation, which makes the kept work; its caller owns it and has not taken the answer.
            val third = send.idleWork { send.connection.newWriteOp(send.id, it) }
            assertSame(third, assertIs<OpSlot.Kept<WriteOp>>(send.kept(), "the third operation's work is kept").work)
            // A second write reaches the half meanwhile: the kept work is out, so it gets work made for it alone.
            val beside = send.idleWork { send.connection.newWriteOp(send.id, it) }
            assertNotSame(third, beside)
            assertEquals(Owned.Busy, beside.claim(), "work made for one write alone is never given to another")
            assertSame(third, assertIs<OpSlot.Kept<WriteOp>>(send.kept()).work, "the half still keeps the same work")

            // Its owner took the answer: the next caller gets the kept work.
            third.answerTaken()
            assertSame(third, send.idleWork { send.connection.newWriteOp(send.id, it) })
        }

    @Test
    fun aHalfRunsItsFirstTwoReadsOnWorkMadeForEachAloneAndKeepsTheWorkOfItsThirdForEveryLaterRead() =
        VirtualPair.with(options) { pair ->
            val client = pair.client.connection
            val stream = client.openStream()
            write(pair, client.newWriteOp(stream.streamId, Reuse.Again), stream).also {
                it.settled()
                it.finished()
            }
            val server = serverSideOf(pair)
            val reads = StreamReads()
            val context = currentCoroutineContext()
            assertSame(OpSlot.Fresh, reads.kept())

            suspend fun readOne(): ReadOp {
                server.write(1)
                val op = client.reading(stream.streamId, 1.hours, reads, context)
                pair.runUntil { !op.hand.isOpen() }
                assertIs<ReadAnswer.Data>(op.taken()).buffer.freeIfNeeded()
                return op
            }
            readOne()
            assertSame(OpSlot.FirstGone, reads.kept(), "the first read's work was made for it alone and is not kept")
            readOne()
            assertSame(OpSlot.SecondGone, reads.kept(), "nor is the second's")
            val third = readOne()
            assertSame(third, assertIs<OpSlot.Kept<ReadOp>>(reads.kept(), "the third read's work is kept").work)
            assertSame(third, readOne(), "every later read runs on the kept work")
        }

    @Test
    fun aFirstReadCancelledWhileItWaitsUsesUpTheFirstOperationAndTheThirdKeepsItsWork() =
        VirtualPair.with(options) { pair ->
            val client = pair.client.connection
            val stream = client.openStream()
            write(pair, client.newWriteOp(stream.streamId, Reuse.Again), stream).also {
                it.settled()
                it.finished()
            }
            val server = serverSideOf(pair)
            val reads = StreamReads()
            val context = currentCoroutineContext()

            val first = launch(start = CoroutineStart.UNDISPATCHED) { client.reading(stream.streamId, 1.hours, reads, context).taken() }
            assertTrue(first.isActive, "the first read waits for bytes")
            first.cancel()
            pair.runUntil { first.isCompleted }
            assertSame(OpSlot.FirstGone, reads.kept(), "a cancelled first read used up the first operation")

            repeat(2) {
                server.write(1)
                val op = client.reading(stream.streamId, 1.hours, reads, context)
                pair.runUntil { !op.hand.isOpen() }
                assertIs<ReadAnswer.Data>(op.taken()).buffer.freeIfNeeded()
            }
            assertIs<OpSlot.Kept<ReadOp>>(reads.kept(), "the second read after it is the third operation: its work is kept")
        }

    /** One byte written on [send] while the pair runs. */
    private suspend fun CoroutineScope.sent(
        pair: VirtualPair,
        send: SendHalf,
    ): WriteResult {
        var result: WriteResult? = null
        launch { result = send.writeAndFree(oneByte(), 1.hours) }
        pair.runUntil { result != null }
        return checkNotNull(result)
    }

    private suspend fun <S : Any> CoroutineScope.opened(
        pair: VirtualPair,
        open: suspend () -> S,
    ): S {
        var made: S? = null
        launch { made = open() }
        pair.runUntil { made != null }
        return checkNotNull(made)
    }

    /** A write of one byte handed to the connection and run until it answered; its caller has not taken the answer. */
    private suspend fun write(
        pair: VirtualPair,
        fresh: WriteOp,
        stream: QuicByteStream,
    ): WriteOp {
        val buffer = oneByte()
        val op = pair.client.connection.submittedBytes(fresh, stream.streamId, buffer, addressOf(buffer), WriteEnd.More, 1.hours)
        pair.runUntil { !op.hand.isOpen() }
        return op
    }

    private fun oneByte(): PlatformBuffer =
        BufferFactory.deterministic().allocate(1.bytes).apply {
            writeByte(1)
            resetForRead()
        }

    private fun addressOf(buffer: PlatformBuffer): Long = assertIs<ReadAddress.At>(NativeBytes.addressOf(buffer)).address

    /** The stream the client wrote, as the server accepted it. */
    private class Served(
        val stream: QuicByteStream,
        private val scope: CoroutineScope,
        private val pair: VirtualPair,
    ) {
        suspend fun write(count: Int) {
            var done = false
            scope.launch {
                repeat(count) {
                    stream.writeFullyFreeing(
                        BufferPool.io.allocate(1.bytes).apply {
                            writeByte(2)
                            resetForRead()
                        },
                        1.hours,
                    )
                }
                done = true
            }
            pair.runUntil { done }
        }
    }

    private suspend fun CoroutineScope.serverSideOf(pair: VirtualPair): Served {
        val server = pair.accept()
        var accepted: QuicByteStream? = null
        launch { accepted = server.acceptStream() }
        pair.runUntil { accepted != null }
        return Served(checkNotNull(accepted), this, pair)
    }
}
