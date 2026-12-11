@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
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
import com.ditchoom.transport.Deadline
import kotlinx.coroutines.currentCoroutineContext
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A [CoreReceiveStream]'s [QuicReadSeam], until HTTP/3's own streams speak the verbs. */
internal class CoreReadSeam(
    private val stream: CoreReceiveStream,
    private val codes: QuicAbortCodes,
) : QuicReadSeam {
    override val id: QuicStreamId get() = stream.id
    override val readPolicy: Deadline get() = stream.readPolicy

    override suspend fun readNext(policy: Deadline): Any = next(policy, ReadWant.of(ReadAtLeast.Any, Unread.Dropped))

    override suspend fun readNextKeeping(
        policy: Deadline,
        atLeast: ReadAtLeast,
    ): Any = next(policy, ReadWant.of(atLeast, Unread.Kept))

    override fun readDone(bytes: ReadBuffer) = stream.done(bytes, Unread.Dropped)

    override fun readKept(bytes: ReadBuffer) = stream.done(bytes, Unread.Kept)

    override suspend fun <T> receiveNext(
        decoder: Decoder<T>,
        framing: FrameDetector,
        maxFrameBytes: ByteCount,
        policy: Deadline,
    ): NextFrame<T> {
        val bound = maxFrameBytes.toIntClamped()
        if (bound !in 1..ReadWant.FRAME_MAX_BYTES) {
            return broke(QuicFrameFailure.BoundOutOfRange(maxFrameBytes.inWholeBytes.bytes, ReadWant.FRAME_MAX_BYTES.toLong().bytes))
        }
        var want = ReadWant.frame(1)
        var held = 0
        while (true) {
            when (val next = next(policy, want)) {
                is ScopedRead.NoData -> return frameless(next, held)
                is ReadBuffer ->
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
                            val inbox = stream.inbox()
                            inbox.holdsFrame(next)
                            return inbox.received(value)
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

    private suspend fun next(
        policy: Deadline,
        want: ReadWant,
    ): Any {
        val inbox =
            when (val opened = stream.openedNow()) {
                is ReadInbox -> opened
                is Reading.AtEnd -> return opened.end
            }
        if (!stream.half.isOpen()) raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        val place = stream.connection.placeOf(currentCoroutineContext())
        return when (val next = inbox.took(inbox.next(deadlineOf(policy), place, want))) {
            is ReadNext.Lent -> next.bytes
            is ReadNext.Held -> next.bytes
            is ReadNext.Ended -> stream.ended(next.end)
            // Bytes are kept for a read that needs no more than there are: the end is not every later read's answer yet.
            is ReadNext.Unmet -> next.end
            is ReadNext.DeadlinePassed -> ScopedRead.DeadlinePassed
            is ReadNext.Closed -> raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
            is ReadNext.Cancelled -> raiseReadCancelled()
            is ReadNext.Busy -> raise(Raised.ReadInProgress(id), QuicCloseCircumstance.Ended)
            is ReadNext.Refused -> raise(next.failure, QuicCloseCircumstance.Ended)
        }
    }

    override fun stop(code: QuicAppErrorCode) = stream.stop(code)
}
