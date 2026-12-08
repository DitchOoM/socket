@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.socket.InPlaceReads
import com.ditchoom.socket.ScopedReads
import com.ditchoom.socket.quic.NextFrame
import com.ditchoom.socket.quic.QuicAbortCodes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicFrameFailure
import com.ditchoom.socket.quic.QuicLoss
import com.ditchoom.socket.quic.QuicReadSeam
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamOrigin
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.ReadAtLeast
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.StreamReceive
import com.ditchoom.socket.quic.asEnd
import com.ditchoom.socket.quic.core.conn.Arrival
import com.ditchoom.socket.quic.core.conn.HandshakeFate
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first

/** A stream the peer opened, in the public shape its handler is given: both directions, or the receiving one alone. */
internal sealed interface CoreIncoming

/** A [ReceiveHalf] as the public [QuicReceiveStream]: every outcome of a read is a value. */
@Published
internal class CoreReceiveStream(
    private val connection: CoreConnection,
    private val half: ReceiveHalf,
    arrival: Arrival,
    private val codes: QuicAbortCodes,
    private val replies: RoomSource,
) : InPlaceReads(),
    QuicReceiveStream,
    QuicReadSeam,
    CoreIncoming {
    private val reading =
        AtomicReference(
            when (arrival) {
                Arrival.Confirmed -> Reading.Open
                Arrival.Early -> Reading.Gated
            },
        )

    override val id: QuicStreamId get() = half.id
    override val readPolicy: ReadPolicy get() = half.readPolicy

    override val origin: QuicStreamOrigin =
        when (arrival) {
            Arrival.Confirmed -> QuicStreamOrigin.Confirmed
            Arrival.Early -> QuicStreamOrigin.Early(connection::established)
        }

    override val scopedReads: ScopedReads get() = this

    override val seam: QuicReadSeam get() = this

    override val mostBytes: Int get() = ReadWant.FRAME_MAX_BYTES

    // Not a suspend function of its own frame: every path ends in the call that waits.
    override suspend fun ask(
        atLeast: Int,
        wait: Duration,
    ): Any =
        when (val now = reading.load()) {
            is ReadInbox -> now.next(wait, connection.placeOf(currentCoroutineContext()), now.wanting(atLeast))
            is Reading.Open -> inboxFrom(now).let { it.next(wait, connection.placeOf(currentCoroutineContext()), it.wanting(atLeast)) }
            is Reading.AtEnd -> ReadNext.Ended(now.end)
            else -> askFirst(atLeast, wait)
        }

    private suspend fun askFirst(
        atLeast: Int,
        wait: Duration,
    ): Any =
        when (val opened = opened()) {
            is ReadInbox -> opened.next(wait, connection.placeOf(currentCoroutineContext()), opened.wanting(atLeast))
            else -> ReadNext.Ended(opened as ScopedRead.End)
        }

    override fun settle(asked: Any): Any =
        when (val next = asked as ReadNext) {
            is ReadNext.Lent -> next.bytes
            is ReadNext.Held -> next.bytes
            is ReadNext.Unmet -> Short
            is ReadNext.Ended -> ended(next.end).asEnd()
            is ReadNext.DeadlinePassed -> DEADLINE_PASSED
            // Our stop answered the read it found waiting; a receiver that took the stream did otherwise.
            is ReadNext.Closed ->
                when (val now = takeNow(1)) {
                    is End -> now
                    else -> raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
                }
            is ReadNext.Busy -> throw readInProgress()
            is ReadNext.Refused ->
                when (val failure = next.failure) {
                    is Raised.ReadRefused -> End.Lost(QuicLoss.ReadRefused)
                    else -> raise(failure, QuicCloseCircumstance.Ended)
                }
        }

    override fun giveBack(
        bytes: ReadBuffer,
        need: Int,
    ) = done(bytes, Unread.Kept, need, ReadWant.FRAME_MAX_BYTES)

    override fun unreadable() = stop(codes.brokenFrame)

    override fun markReplaySafe() {
        reading.compareAndSet(Reading.Gated, Reading.Open)
    }

    override suspend fun readNext(policy: ReadPolicy): Any = next(policy, ReadWant.of(ReadAtLeast.Any, Unread.Dropped))

    override suspend fun readNextKeeping(
        policy: ReadPolicy,
        atLeast: ReadAtLeast,
    ): Any = next(policy, ReadWant.of(atLeast, Unread.Kept))

    override fun readDone(bytes: ReadBuffer) = done(bytes, Unread.Dropped)

    override fun readKept(bytes: ReadBuffer) = done(bytes, Unread.Kept)

    override suspend fun <T> receiveNext(
        decoder: Decoder<T>,
        framing: FrameDetector,
        maxFrameBytes: Int,
        policy: ReadPolicy,
    ): NextFrame<T> {
        val bound = maxFrameBytes
        if (bound !in 1..ReadWant.FRAME_MAX_BYTES) {
            return broke(QuicFrameFailure.BoundOutOfRange(bound.toLong(), ReadWant.FRAME_MAX_BYTES.toLong()))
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
                            done(next, Unread.Kept, frame.need, bound)
                        }
                        is HeldFrame.Refused -> {
                            done(next, Unread.Kept)
                            return broke(frame.failure)
                        }
                        is HeldFrame.Whole -> {
                            val value =
                                decodeHeld(decoder, next, frame.bytes) { failure ->
                                    done(next, Unread.Kept)
                                    return broke(failure)
                                }
                            val inbox = inbox()
                            inbox.holdsFrame(next)
                            return inbox.received(value)
                        }
                    }
            }
        }
    }

    override fun receiveDone() = inbox().frameDone()

    /** The stream's inbox, which every read that lent bytes went through. */
    private fun inbox(): ReadInbox =
        when (val now = reading.load()) {
            is ReadInbox -> now
            is Reading.Received -> now.inbox
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Receiver ->
                raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        }

    /** A frame the stream can never give: the stream is stopped with the connection's code, and the receive answers [failure]. */
    private fun broke(failure: QuicFrameFailure): ScopedRead.NoData {
        stop(codes.brokenFrame)
        return ScopedRead.Broken(failure)
    }

    /** The stream's inbox, made by its first read, which waits for an early stream's handshake; or the end the stream already gave. */
    private suspend fun opened(): Any =
        when (val now = reading.load()) {
            is ReadInbox -> now
            is Reading.AtEnd -> now.end
            is Reading.Receiver, is Reading.Received ->
                raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
            is Reading.Open -> inboxFrom(now)
            is Reading.Gated ->
                when (val end = confirmed()) {
                    is EdgeEnd.Open -> inboxFrom(now)
                    is EdgeEnd.Ended ->
                        when (end.handshake) {
                            is HandshakeFate.Completed -> inboxFrom(now)
                            is HandshakeFate.NotCompleted -> ended(ScopedRead.End.ConnectionEnded(publicEndOf(end.end)))
                        }
                }
        }

    private suspend fun next(
        policy: ReadPolicy,
        want: ReadWant,
    ): Any {
        val inbox =
            when (val now = reading.load()) {
                is ReadInbox -> now
                is Reading.Open -> inboxFrom(now)
                else ->
                    when (val opened = opened()) {
                        is ReadInbox -> opened
                        else -> return opened
                    }
            }
        if (!half.isOpen()) raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        val place = connection.placeOf(currentCoroutineContext())
        return when (val next = inbox.next(deadlineOf(policy), place, want)) {
            is ReadNext.Lent -> next.bytes
            is ReadNext.Held -> next.bytes
            is ReadNext.Ended -> ended(next.end)
            // Bytes are kept for a read that needs no more than there are: the end is not every later read's answer yet.
            is ReadNext.Unmet -> next.end
            is ReadNext.DeadlinePassed -> ScopedRead.DeadlinePassed
            is ReadNext.Closed -> raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
            is ReadNext.Busy -> raise(Raised.ReadInProgress(id), QuicCloseCircumstance.Ended)
            is ReadNext.Refused -> raise(next.failure, QuicCloseCircumstance.Ended)
        }
    }

    private fun done(
        bytes: ReadBuffer,
        unread: Unread,
        need: Int = 0,
        bound: Int = LentBytes.ROOM,
    ) {
        when (val now = reading.load()) {
            is ReadInbox -> now.done(bytes, unread, need, bound)
            is Reading.Received -> now.inbox.done(bytes, unread, need, bound)
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Receiver ->
                raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        }
    }

    /** The stream's inbox, made by its first read and kept until the stream is let go. */
    private fun inboxFrom(from: Reading): ReadInbox {
        val made = ReadInbox(connection, id)
        if (reading.compareAndSet(from, made)) return made
        made.discard()
        return when (val now = reading.load()) {
            is ReadInbox -> now
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Receiver, is Reading.Received ->
                raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        }
    }

    override fun stop(code: QuicAppErrorCode) {
        weEnded(End.WeReset(code))
        half.stop(code)
        when (val now = reading.load()) {
            is ReadInbox -> now.letGo()
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Receiver, is Reading.Received -> Unit
        }
    }

    override fun receive(receiver: QuicStreamReceiver): StreamReceive {
        val from =
            when (val now = reading.load()) {
                is Reading.AtEnd, is Reading.Receiver, is Reading.Received -> return StreamReceive.NotReceiving.AlreadyReading
                is Reading.Gated ->
                    when (val end = connection.end()) {
                        is EdgeEnd.Ended ->
                            when (end.handshake) {
                                is HandshakeFate.Completed -> now
                                is HandshakeFate.NotCompleted ->
                                    return StreamReceive.NotReceiving.Ended(publicEndOf(end.end).asEnd())
                            }
                        is EdgeEnd.Open ->
                            when (connection.state.value) {
                                is ConnectionPhase.Established -> now
                                is ConnectionPhase.Handshaking, is ConnectionPhase.Closed -> return StreamReceive.NotReceiving.NotReplaySafe
                            }
                    }
                is Reading.Open, is ReadInbox -> now
            }
        if (!half.isOpen()) return StreamReceive.NotReceiving.AlreadyReading
        // Reads went through the stream's read inbox: the receiver takes what it keeps, unless a read's block has the bytes.
        val before =
            when (from) {
                is ReadInbox ->
                    when (from.passOn()) {
                        Pass.Passed -> InboxBefore.Reads(from)
                        Pass.InRead -> return StreamReceive.NotReceiving.AlreadyReading
                    }
                is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Receiver, is Reading.Received -> InboxBefore.Nothing
            }
        val lane =
            when (val entry = connection.handlers.enter()) {
                is LaneEntry.Entered -> entry.lane
                is LaneEntry.Refused -> {
                    unpass(before)
                    return StreamReceive.NotReceiving.Ended(endNow().asEnd())
                }
            }
        val taken =
            when (from) {
                is ReadInbox -> Reading.Received(from)
                is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Receiver, is Reading.Received -> Reading.Receiver
            }
        if (!reading.compareAndSet(from, taken)) {
            unpass(before)
            connection.handlers.left()
            return StreamReceive.NotReceiving.AlreadyReading
        }
        val inbox = StreamInbox(connection, id, lane, receiver, codes.handlerFailed, before)
        replies.listen(inbox)
        connection.handToLoop(inbox)
        return StreamReceive.Receiving
    }

    /** The connection's end as of now, for a stream that can take no receiver because the endpoint stopped. */
    private fun endNow(): QuicConnectionEnd =
        when (val end = connection.end()) {
            is EdgeEnd.Ended -> publicEndOf(end.end)
            is EdgeEnd.Open -> publicEndOf(ConnEnd.Released)
        }

    /** The block that owned this stream returned: a direction not read to its end is stopped. */
    fun complete() {
        val was = reading.load()
        if (was is Reading.Gated || was is Reading.Open || was is ReadInbox) weEnded(End.WeReset(codes.leftUnread))
        when (val now = was) {
            is Reading.AtEnd, is Reading.Receiver, is Reading.Received -> Unit
            is Reading.Gated, is Reading.Open -> half.stop(codes.leftUnread)
            is ReadInbox -> {
                half.stop(codes.leftUnread)
                now.letGo()
            }
        }
    }

    /** Whether a read has answered that the stream gives no more. */
    fun readState(): PlainState =
        when (reading.load()) {
            is Reading.AtEnd, is Reading.Receiver, is Reading.Received -> PlainState.Done
            is Reading.Gated, is Reading.Open, is ReadInbox -> PlainState.Open
        }

    /** How the connection stands once the handshake an early stream waits for completed, or the connection ended. */
    private suspend fun confirmed(): EdgeEnd {
        connection.state.first { it !is ConnectionPhase.Handshaking }
        return connection.end()
    }

    /** A read met the stream's [end]: every read after answers it too. A receiver that took the stream keeps it. */
    private fun ended(end: ScopedRead.End): ScopedRead.End {
        when (val now = reading.load()) {
            is Reading.Gated, is Reading.Open, is ReadInbox -> reading.compareAndSet(now, atEnd(end))
            is Reading.AtEnd, is Reading.Receiver, is Reading.Received -> Unit
        }
        return end
    }
}

/** A passed deadline, made once. */
internal val DEADLINE_PASSED = DeadlinePassed(0)
