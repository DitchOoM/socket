@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.WaitEnd
import com.ditchoom.sansio.Clock
import kotlinx.coroutines.currentCoroutineContext
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** A [CoreReceiveStream]'s [QuicReadSeam], until HTTP/3's own streams speak the verbs. */
internal class CoreReadSeam(
    private val stream: CoreReceiveStream,
    private val codes: QuicAbortCodes,
) : QuicReadSeam {
    override val id: QuicStreamId get() = stream.id
    override val readPolicy: Deadline get() = stream.readPolicy
    override val clock: Clock get() = stream.connection.clocks.monotonic

    override suspend fun readNext(policy: Deadline): Any = next(deadlineOf(policy), ReadWant.of(ReadAtLeast.Any, Unread.Dropped))

    override suspend fun readNextKeeping(
        until: WaitEnd,
        atLeast: ReadAtLeast,
    ): Any = next(until.left(clock), ReadWant.of(atLeast, Unread.Kept))

    override fun readDone(bytes: ReadBuffer) = stream.done(bytes, Unread.Dropped)

    override fun readKept(bytes: ReadBuffer) = stream.done(bytes, Unread.Kept)

    override suspend fun <T> receiveNext(
        decoder: Decoder<T>,
        framing: FrameDetector,
        maxFrameBytes: ByteCount,
        until: WaitEnd,
    ): NextFrame<T> {
        val bound = maxFrameBytes.toIntClamped()
        if (bound !in 1..ReadWant.FRAME_MAX_BYTES) {
            return broke(QuicFrameFailure.BoundOutOfRange(maxFrameBytes.inWholeBytes.bytes, ReadWant.FRAME_MAX_BYTES.toLong().bytes))
        }
        var want = ReadWant.frame(1)
        var held = 0
        while (true) {
            when (val next = nextFrame(until, want, decoder, framing, bound)) {
                is ScopedRead.NoData -> return frameless(next, held)
                is ReadBuffer -> {
                    val inbox = stream.inbox()
                    when (val ask = inbox.asked()) {
                        is NoAsk -> Unit
                        is Asking ->
                            when (ask.ask.answer) {
                                // The loop decoded the frame in the pass that read it: the value is here and the bytes are past it.
                                LoopAnswer.Decoded -> {
                                    val value = ask.ask.takeValue(decoder)
                                    inbox.holdsFrame(next)
                                    return inbox.received(value)
                                }
                                LoopAnswer.Broke -> {
                                    val failure = ask.ask.takeFailure()
                                    stream.done(next, Unread.Kept)
                                    return broke(failure)
                                }
                                LoopAnswer.None -> Unit
                            }
                    }
                    when (val frame = heldFrame(next, framing, bound)) {
                        is HeldFrame.Partial -> {
                            held = next.remaining()
                            want = ReadWant.frame(frame.need)
                            stream.done(next, Unread.Kept, frame.need, bound)
                        }
                        is HeldFrame.Refused -> {
                            stream.done(next, Unread.Kept)
                            return broke(frame.failure)
                        }
                        is HeldFrame.Whole -> {
                            val value =
                                decodeHeld(decoder, next, frame.bytes) { failure ->
                                    stream.done(next, Unread.Kept)
                                    return broke(failure)
                                }
                            stream.connection.counts.frameDecodedByReader()
                            inbox.holdsFrame(next)
                            return inbox.received(value)
                        }
                    }
                }
            }
        }
    }

    override fun receiveDone() = stream.inbox().frameDone()

    /** A frame the stream can never give: the stream is stopped with the connection's code, and the receive answers [failure]. */
    private fun broke(failure: QuicFrameFailure): ScopedRead.NoData {
        stream.stop(codes.brokenFrame)
        return ScopedRead.Broken(failure)
    }

    /**
     * A plain read. Where its inbox is there (every read but an early stream's first), it goes straight to [inboxRead], a tail
     * call: this function suspends nowhere itself, so it makes no suspend frame, and the read's one frame is [inboxRead]'s, which
     * holds only what it needs after the park.
     */
    private suspend fun next(
        wait: Duration,
        want: ReadWant,
    ): Any =
        when (val now = stream.openedWithoutWaiting()) {
            is ReadInbox -> inboxRead(now, wait, want)
            is Reading.AtEnd -> now.end
            is Reading.Gated, is Reading.Open, is Reading.Given, is Reading.Received -> waitedNext(WaitEnd.of(wait, clock), want)
        }

    /** A plain read of a stream that may wait for its handshake first: the frame of the rare read. */
    private suspend fun waitedNext(
        until: WaitEnd,
        want: ReadWant,
    ): Any = parked(until, want) { NoQuestion }

    /** The parked read of [inbox]: what the loop answers is taken here, on the caller's thread. */
    private suspend fun inboxRead(
        inbox: ReadInbox,
        wait: Duration,
        want: ReadWant,
    ): Any {
        if (!stream.half.isOpen()) {
            inbox.letGo()
            raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        }
        val place = stream.connection.placeOf(currentCoroutineContext())
        // Nothing is held on the operand stack across the park: what a suspend frame spills is what is live there.
        val parked = inbox.next(wait, place, want, NoQuestion)
        return answered(inbox.took(parked))
    }

    /** A receive's read: the loop may decode its frame while the read is parked, and the ask is let go when the read comes back. */
    private suspend fun nextFrame(
        until: WaitEnd,
        want: ReadWant,
        decoder: Decoder<*>,
        framing: FrameDetector,
        bound: Int,
    ): Any = parked(until, want) { inbox -> inbox.ask(decoder, framing, bound) }

    private suspend inline fun parked(
        until: WaitEnd,
        want: ReadWant,
        asking: (ReadInbox) -> Question,
    ): Any {
        val inbox =
            when (val opened = stream.openedNow()) {
                is ReadInbox -> opened
                is Reading.AtEnd -> return opened.end
            }
        if (!stream.half.isOpen()) {
            // The stream was stopped before this read made its inbox: the inbox (and the buffer it took) is the stream's to let go,
            // for nothing else will, and no read will park on it.
            inbox.letGo()
            raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        }
        val place = stream.connection.placeOf(currentCoroutineContext())
        // What the loop may do for this read is fixed here, and travels with the read: nothing the next read asks changes it.
        val question = asking(inbox)
        return answered(inbox.took(inbox.next(until.left(clock), place, want, question)))
    }

    /** What a read's caller does with [next], the loop's answer, which it took: the bytes or the end, or the raise. */
    private fun answered(next: ReadNext): Any =
        when (next) {
            is ReadNext.Lent -> next.bytes
            is ReadNext.Held -> next.bytes
            is ReadNext.Ended -> stream.ended(next.end)
            // Bytes are kept for a read that needs no more than there are: the end is not every later read's answer yet.
            is ReadNext.Unmet -> next.told
            is ReadNext.DeadlinePassed -> ScopedRead.DeadlinePassed
            is ReadNext.Closed -> raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
            is ReadNext.Cancelled -> raiseCancelled(next.caller)
            is ReadNext.Busy -> raise(Raised.ReadInProgress(id), QuicCloseCircumstance.Ended)
            is ReadNext.Refused -> raise(next.failure, QuicCloseCircumstance.Ended)
        }

    override fun stop(code: QuicAppErrorCode) = stream.stop(code)

    override fun stopAfterLooking(code: QuicAppErrorCode) = stream.stopAfterLooking(code)
}
