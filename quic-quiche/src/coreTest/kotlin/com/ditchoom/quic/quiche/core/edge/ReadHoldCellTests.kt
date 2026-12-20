@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The connection's end and a read, put in one order by hand: the end has published that the buffer keeps bytes and
 * has not yet told the connection, and a read is made at that moment.
 */
class ReadHoldCellTests {
    @Test
    fun aReadMadeBetweenTheEndsPublishAndItsNoticeIsLentTheKeptBytes() {
        val hold = HoldModel()
        hold.holds(10)
        var between: ReadNext = ReadNext.Busy
        hold.between = { between = hold.read(4) }
        hold.end()
        assertSame(HoldModel.LENT, between, "the read between the end's steps missed the kept bytes")
        assertIs<ReadHold.EndedKept>(hold.now())
        assertSame(HoldModel.LENT, hold.read(6))
        assertEquals(0, hold.endBeforeBytes.load())
        assertEquals(0, hold.seenTwice.load())
    }

    /**
     * The loop lends the kept bytes and the stream's end to a parked read, and before it asks whether the stream is
     * settled, the read's block takes one byte and returns and the caller's next read parks. Bytes are still kept for
     * that read, so the stream is not settled: settling it let the connection drop the stream's entry while a read still
     * needed the loop, and that read made the entry again, never to end (one per HTTP/3 response).
     */
    @Test
    fun aReadParkedBetweenALastLendAndTheSpentCheckKeepsTheStreamUnsettled() =
        recordedBlocking {
            val hold = HoldModel()
            hold.holds(10)
            val parked = ArrayList<CancellableContinuation<ReadNext>>()
            launch(start = CoroutineStart.UNDISPATCHED) {
                suspendCancellableCoroutine<ReadNext> {
                    parked.add(it)
                    hold.waits(it, 10)
                }
            }
            assertSame(Landed.First, hold.lendsLastTo(assertIs<ReadHold.Waiting>(hold.now())))
            // Between the lend and the loop's check: the block returns with nine bytes kept, and the next read parks.
            hold.blockReturns(1)
            launch(start = CoroutineStart.UNDISPATCHED) {
                suspendCancellableCoroutine<ReadNext> {
                    parked.add(it)
                    hold.waits(it, 9)
                }
            }
            assertIs<ReadHold.Waiting>(hold.now())
            assertSame(Retry.Again, hold.spent(END), "nine bytes are kept for the parked read, yet the stream settled")
            for (caller in parked) caller.cancel()
        }

    /**
     * A stream per request: the echo's bytes and FIN arrive together, so the read that takes them is lent them as the stream's
     * last. Its block's return settles the stream (frees the buffer, lets its entry go) from where the read was made, whatever
     * the block kept, and never by waking the loop thread: that was a wake-up a request, and skipping it leaked the buffer.
     */
    @Test
    fun aLastReadsReturnSettlesTheStreamWhereTheReadWasMadeWhateverItKept() =
        recordedBlocking {
            for (take in intArrayOf(10, 1)) {
                val hold = HoldModel()
                hold.holds(10)
                launch(start = CoroutineStart.UNDISPATCHED) {
                    suspendCancellableCoroutine<ReadNext> { hold.waits(it, 10) }
                }
                val waiting = assertIs<ReadHold.Waiting>(hold.now())
                assertSame(Landed.First, hold.lendsLastTo(waiting))
                hold.blockReturns(take)
                assertEquals(1, hold.settled.load(), "a last read that took $take of 10 bytes was not settled")
                assertEquals(0, hold.handedToLoop.load(), "the loop was woken for a read made on a thread that may enter")
                (waiting.caller as CancellableContinuation<*>).cancel()
            }
            Unit
        }

    /**
     * The last read took every byte: its block's return frees the buffer and the stream is spent as it returns, so the read
     * that follows is answered the end at once and the loop is not waited for; the loop is still told, to let the entry go.
     */
    @Test
    fun aLastReadThatTookEveryByteLeavesTheStreamSpentAsItsBlockReturns() =
        recordedBlocking {
            val hold = HoldModel()
            hold.holds(10)
            launch(start = CoroutineStart.UNDISPATCHED) {
                suspendCancellableCoroutine<ReadNext> { hold.waits(it, 10) }
            }
            val waiting = assertIs<ReadHold.Waiting>(hold.now())
            assertSame(Landed.First, hold.lendsLastTo(waiting))
            hold.blockReturns(10)
            assertIs<ReadHold.Spent>(hold.now())
            assertEquals(1, hold.freed.load(), "the buffer went back once")
            assertEquals(1, hold.settled.load())
            assertSame(HoldModel.END, hold.read(1), "the read after the last one is answered the end without parking")
            hold.runs()
            assertEquals(1, hold.freed.load(), "the loop's settle did not free it again")
            (waiting.caller as CancellableContinuation<*>).cancel()
            Unit
        }

    /** The last read left bytes: they are the next read's, in order, before the end, so the loop has the stream. */
    @Test
    fun aLastReadThatLeftBytesKeepsThemForTheNextReadBeforeTheEnd() =
        recordedBlocking {
            val hold = HoldModel()
            hold.holds(10)
            launch(start = CoroutineStart.UNDISPATCHED) {
                suspendCancellableCoroutine<ReadNext> { hold.waits(it, 1) }
            }
            val waiting = assertIs<ReadHold.Waiting>(hold.now())
            assertSame(Landed.First, hold.lendsLastTo(waiting))
            hold.blockReturns(3)
            assertIs<ReadHold.Idle>(hold.now())
            assertEquals(7, hold.kept())
            assertEquals(0, hold.freed.load(), "bytes are kept: the buffer stays")
            hold.runs()
            assertEquals(7, hold.kept())
            (waiting.caller as CancellableContinuation<*>).cancel()
            Unit
        }

    /** The caller of the last read was cancelled as the bytes landed: its block never runs, every byte stays for the next read. */
    @Test
    fun aLastReadWhoseCallerWasCancelledAsItLandedKeepsEveryByte() =
        recordedBlocking {
            val hold = HoldModel()
            hold.holds(10)
            launch(start = CoroutineStart.UNDISPATCHED) {
                suspendCancellableCoroutine<ReadNext> { hold.waits(it, 10) }
            }
            val waiting = assertIs<ReadHold.Waiting>(hold.now())
            assertSame(Landed.First, hold.lendsLastTo(waiting))
            hold.cancelledAfterLend()
            assertIs<ReadHold.Idle>(hold.now())
            assertEquals(10, hold.kept())
            assertEquals(0, hold.freed.load())
            (waiting.caller as CancellableContinuation<*>).cancel()
            Unit
        }

    @Test
    fun aReadThatTakesEveryKeptByteBeforeTheEndsNoticeLeavesTheStreamRead() {
        val hold = HoldModel()
        hold.holds(10)
        hold.between = { hold.read(10) }
        hold.end()
        assertIs<ReadHold.Left>(hold.now())
        assertEquals(0, hold.unread.load(), "every kept byte was read, yet the stream is left unread")
    }

    @Test
    fun aBlockThatTakesEveryByteAndReturnsBeforeTheEndsNoticeLeavesTheStreamRead() {
        val hold = HoldModel()
        hold.holds(10)
        hold.lendsToBlock()
        hold.between = { hold.blockReturns(10) }
        hold.end()
        assertIs<ReadHold.Left>(hold.now())
        assertEquals(0, hold.unread.load(), "every lent byte was read, yet the stream is left unread")
    }

    /**
     * The flight of an HTTP/3 response whose body read came back empty: a keeping read that needs one byte more than the
     * stream keeps parks after the FIN, and the loop, entered in place, finds it short. Before the loop answers it, the
     * read's job is cancelled and the body read parks, needing one byte of the nineteen kept. The short answer is the
     * cancelled read's: the body read must still wait, and be lent the nineteen bytes.
     */
    @Test
    fun aShortAnswerDecidedForACancelledReadNeverReachesTheReadParkedAfterIt() {
        val hold = HoldModel()
        hold.holds(19)
        val keeping = hold.parks(20)
        assertTrue(keeping.published)
        var body = keeping
        hold.drains {
            hold.cancelledAt(keeping.waiting.epoch)
            body = hold.parks(1)
        }
        assertEquals(1, keeping.caller.cancelled.load(), "the cancelled read was not answered its cancellation")
        assertTrue(body.published, "the body read did not park")
        assertEquals(0, body.caller.short.load(), "the body read was answered the short end the loop decided for the cancelled read")
        assertSame(body.waiting, hold.now())
        assertSame(Landed.First, hold.drains())
        hold.blockReturns(19)
        assertEquals(19, hold.seenCount())
        assertEquals(1, body.caller.resumed.load())
    }

    /**
     * The loop looked at a receive's read, decoded its frame with what that read asked, and the read was cancelled before the
     * lend; the receive made next asks for another decoder. Before a read carried its question the loop decoded on the stream's
     * shared ask, which the next receive had armed, and its answer was the next read's: a frame decoded by the wrong decoder.
     * The decode is bound to the read it was for: its lend comes too late, nothing is published, and the next read's own pass
     * decodes with its own.
     */
    @Test
    fun aFrameDecodedForACancelledReadIsNeverAnsweredToTheReadParkedAfterIt() {
        val ask = FrameAsk()
        val hold = HoldModel()
        hold.holds(19)
        val first = TagDecoder(1)
        val next = TagDecoder(2)
        val cancelled = hold.parks(1, ask.ask(first, ModelFraming, 64))
        assertTrue(cancelled.published)
        var body = cancelled
        assertSame(
            Landed.Late,
            hold.drainsDecoding {
                hold.cancelledAt(cancelled.waiting.epoch)
                body = hold.parks(1, ask.ask(next, ModelFraming, 64))
            },
        )
        assertTrue(body.published, "the next read did not park")
        assertEquals(LoopAnswer.None, ask.answer, "the frame decoded for the cancelled read was published")
        assertEquals(0, hold.lentDecoded.load())
        assertSame(Landed.First, hold.drainsDecoding())
        assertEquals(LoopAnswer.Decoded, ask.answer)
        assertEquals(2, ask.takeValue(next), "the next read was answered a frame decoded for another read")
        assertEquals(2, hold.decodes.load())
    }

    /** The control: the decode on the shared ask answers the read parked after the cancelled one with a frame no read lent it. */
    @Test
    fun theSharedAskAnswersTheReadParkedAfterTheCancelledOneAFrameItWasNotLent() {
        val ask = FrameAsk()
        val hold = HoldModel()
        hold.holds(19)
        val cancelled = hold.parks(1, ask.ask(TagDecoder(1), ModelFraming, 64))
        assertSame(
            Landed.Late,
            hold.drainsDecoding(onSharedAsk = true) {
                hold.cancelledAt(cancelled.waiting.epoch)
                hold.parks(1, ask.ask(TagDecoder(2), ModelFraming, 64))
            },
        )
        assertEquals(LoopAnswer.Decoded, ask.answer, "the control no longer shows the shared ask being written by a stale decode")
        assertEquals(0, hold.lentDecoded.load())
    }

    /** A decode made for a read the cancellation moved first is dropped with the late lend: nothing is published. */
    @Test
    fun aFrameDecodedForAReadCancelledWithNothingParkedAfterItIsNotKept() {
        val ask = FrameAsk()
        val hold = HoldModel()
        hold.holds(19)
        val cancelled = hold.parks(1, ask.ask(TagDecoder(1), ModelFraming, 64))
        assertSame(Landed.Late, hold.drainsDecoding { hold.cancelledAt(cancelled.waiting.epoch) })
        assertEquals(LoopAnswer.None, ask.answer)
        assertEquals(1, cancelled.caller.cancelled.load())
    }

    private companion object {
        val END = ReadEnd.Ended(HoldModel.END)
    }
}
