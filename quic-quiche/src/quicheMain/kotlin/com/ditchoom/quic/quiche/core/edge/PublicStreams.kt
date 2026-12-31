@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.InPlaceReads
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.loop.Published
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicLoss
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StopSkippedWhy
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.observe.readGivenBack
import com.ditchoom.quic.quiche.core.observe.stopSkipped
import com.ditchoom.sansio.Clock
import com.ditchoom.transport.ScopedReads
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** A stream the peer opened, in the public shape its handler is given: both directions, or the receiving one alone. */
internal sealed interface CoreIncoming

/** A connection's streams in their public shapes. */
internal class PublicStreams(
    private val connection: CoreConnection,
    private val codes: QuicAbortCodes,
) {
    fun sending(half: SendHalf) = CoreSendStream(connection, half, codes)

    fun both(
        stream: BidiStream,
        arrival: Arrival,
    ): CoreBidiStream = both(stream.send, stream.receive, arrival)

    /** The two halves of a stream this side opened, wrapped without a [BidiStream] to hold them between. */
    fun both(
        sendHalf: SendHalf,
        receiveHalf: ReceiveHalf,
        arrival: Arrival,
    ): CoreBidiStream {
        val send = CoreSendStream(connection, sendHalf, codes)
        return CoreBidiStream(send, CoreReceiveStream(connection, receiveHalf, arrival, codes, send.outbox))
    }

    fun incoming(stream: IncomingStream): CoreIncoming =
        when (stream) {
            is IncomingStream.Bidirectional -> both(stream.stream, stream.arrival)
            is IncomingStream.ReceiveOnly -> CoreReceiveStream(connection, stream.receive, stream.arrival, codes, NoRoomSource)
        }
}

/** A [ReceiveHalf] as the public [QuicReceiveStream]: every outcome of a read is a value. */
@Published
internal class CoreReceiveStream(
    val connection: CoreConnection,
    val half: ReceiveHalf,
    /** Whether it arrived before the handshake was confirmed. */
    val arrival: Arrival,
    private val codes: QuicAbortCodes,
    private val replies: RoomSource,
) : InPlaceReads<ReadNext>(half.maxFrameBytes),
    QuicReceiveStream,
    CoreIncoming {
    private val reading =
        AtomicReference(
            when (arrival) {
                Arrival.Confirmed -> Reading.Open
                Arrival.Early -> Reading.Gated
            },
        )

    override val id: QuicStreamId get() = half.id
    override val readPolicy: Deadline get() = half.readPolicy
    override val maxFrameBytes: ByteCount get() = half.maxFrameBytes

    override val scopedReads: ScopedReads get() = this

    // The connection's: nothing of this stream's own is spent on a clock.
    override val clock: Clock get() = connection.clocks.monotonic

    /** Made once with the stream, as the sending direction's is. */
    override val seam: QuicReadSeam = CoreReadSeam(this, codes)

    override val mostBytes: ByteCount get() = ReadWant.FRAME_MAX_BYTES.bytes

    // Not a suspend function of its own frame: every path ends in the call that waits.
    override suspend fun ask(
        atLeast: Int,
        wait: Duration,
    ): ReadNext =
        when (val now = reading.load()) {
            is ReadInbox -> now.next(wait, connection.placeOf(currentCoroutineContext()), wanting(atLeast), NoQuestion)
            is Reading.Open ->
                inboxFrom(
                    now,
                ).let { it.next(wait, connection.placeOf(currentCoroutineContext()), wanting(atLeast), NoQuestion) }
            is Reading.AtEnd -> ReadNext.Ended(now.end)
            is Reading.Gated, is Reading.Given, is Reading.Received -> askFirst(atLeast, wait)
        }

    private suspend fun askFirst(
        atLeast: Int,
        wait: Duration,
    ): ReadNext =
        when (val opened = opened()) {
            is ReadInbox -> opened.next(wait, connection.placeOf(currentCoroutineContext()), wanting(atLeast), NoQuestion)
            is Reading.AtEnd -> ReadNext.Ended(opened.end)
        }

    override fun settle(asked: ReadNext): Any =
        when (val next = taken(asked)) {
            is ReadNext.Lent -> next.bytes
            is ReadNext.Held -> next.bytes
            is ReadNext.Unmet -> Short
            is ReadNext.Ended -> ended(next.end).asEnd()
            is ReadNext.DeadlinePassed -> DEADLINE_PASSED
            // Our stop answered the read it found waiting; a receiver that took the stream did otherwise.
            is ReadNext.Closed ->
                endedByUs { raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended) }
            is ReadNext.Cancelled -> raiseCancelled(next.caller)
            is ReadNext.Busy -> readInProgress()
            is ReadNext.Refused ->
                if (next.failure is Raised.ReadRefused) End.Lost(QuicLoss.ReadRefused) else raise(next.failure, QuicCloseCircumstance.Ended)
        }

    override fun giveBack(
        bytes: ReadBuffer,
        need: Int,
    ) {
        // Told here, where the hand-back is: one read that keeps asking for more than it is shown is seen by its repeats.
        if (bytes.remaining() < need) connection.counts.facts.readGivenBack(id.id, bytes.remaining(), need)
        done(bytes, Unread.Kept, need, ReadWant.FRAME_MAX_BYTES)
    }

    override fun unreadable() = stop(codes.brokenFrame)

    /** The app vouched for a replay of an early stream ([com.ditchoom.io.Arrival.Early.acceptReplay]): its reads need not wait for the handshake. */
    fun replaySafe() {
        reading.compareAndSet(Reading.Gated, Reading.Open).let { }
    }

    /** [asked], once its caller took it: a read that parked records its stage. */
    private fun taken(asked: ReadNext): ReadNext =
        when (val now = reading.load()) {
            is ReadInbox -> now.took(asked)
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Given, is Reading.Received -> asked
        }

    /** The stream's inbox, which every read that lent bytes went through. */
    fun inbox(): ReadInbox =
        when (val now = reading.load()) {
            is ReadInbox -> now
            is Reading.Received -> now.inbox
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Given ->
                raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        }

    /**
     * What a read finds with no wait: the stream's inbox (made now when this is the first read) or its end, which a read goes on from
     * with no suspend frame of its own. Anything else ([Reading.Gated], a receiver's) is the slow path's, which [opened] answers.
     */
    fun openedWithoutWaiting(): Reading =
        when (val now = reading.load()) {
            is ReadInbox -> now
            is Reading.Open -> inboxFrom(now)
            is Reading.Gated, is Reading.AtEnd, is Reading.Given, is Reading.Received -> now
        }

    /** [opened], inline while no handshake is waited for, so a read makes no frame for it. */
    suspend inline fun openedNow(): Reading.Opened =
        when (val now = reading.load()) {
            is ReadInbox -> now
            is Reading.Open -> inboxFrom(now)
            is Reading.Gated, is Reading.AtEnd, is Reading.Given, is Reading.Received -> opened()
        }

    /** The stream's inbox, made by its first read, which waits for an early stream's handshake; or the end the stream already gave. */
    suspend fun opened(): Reading.Opened =
        when (val now = reading.load()) {
            is ReadInbox -> now
            is Reading.AtEnd -> now
            is Reading.Given, is Reading.Received ->
                raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
            is Reading.Open -> inboxFrom(now)
            is Reading.Gated ->
                when (val end = confirmed()) {
                    is EdgeEnd.Open -> inboxFrom(now)
                    is EdgeEnd.Ended ->
                        when (end.handshake) {
                            is HandshakeFate.Completed -> inboxFrom(now)
                            is HandshakeFate.NotCompleted -> atEnd(ended(ScopedRead.End.ConnectionEnded(publicEndOf(end.end))))
                        }
                }
        }

    fun done(
        bytes: ReadBuffer,
        unread: Unread,
        need: Int = 0,
        bound: Int = LentBytes.ROOM,
    ) {
        when (val now = reading.load()) {
            is ReadInbox -> now.done(bytes, unread, need, bound)
            is Reading.Received -> now.inbox.done(bytes, unread, need, bound)
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Given ->
                raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        }
    }

    /** The stream's inbox, made by its first read and kept until the stream is let go. */
    fun inboxFrom(from: Reading): ReadInbox {
        val made = ReadInbox(connection, id)
        if (reading.compareAndSet(from, made)) return made
        return when (val now = reading.load()) {
            is ReadInbox -> now
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Given, is Reading.Received ->
                raise(Raised.StreamClosed(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
        }
    }

    private fun endGiven(): Boolean =
        when (val now = reading.load()) {
            is ReadInbox -> now.endGiven()
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Given, is Reading.Received -> false
        }

    /** A direction a link has is over for its callers: the link alone stops it. One a link only asks for is stopped if it stays theirs. */
    override fun stop(code: QuicAppErrorCode) {
        linked({ return it.owes { stop(code) } }) {}
        weEnded(End.WeClosed(code))
        // A link may have taken it since this looked.
        if (half.stop(code) == Stopping.Already) linked({ return it.owes { stop(code) } }) {}
        when (val now = reading.load()) {
            is ReadInbox -> now.letGo()
            is StreamInbox -> now.stopped()
            is Reading.Received -> now.receiver.stopped()
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Linked -> Unit
        }
    }

    /** See [com.ditchoom.quic.QuicReadSeam.stopAfterLooking]: inside the connection, the read parked is answered what is held, else stopped. */
    fun stopAfterLooking(code: QuicAppErrorCode) {
        if (!half.isOpen()) return
        // Inside, once the stream was looked at: a stream that already gave its end keeps it (the app's next read gets the peer's end,
        // not ours), whatever order the session's end and that read came in.
        connection.lookThenStop(
            id,
            Runnable {
                if (endGiven()) {
                    connection.counts.facts.stopSkipped(id.id, StopSkippedWhy.EndAlreadyGiven)
                } else {
                    stop(code)
                }
            },
        )
    }

    override fun receive(receiver: QuicStreamReceiver): StreamReceive {
        val from =
            when (val now = reading.load()) {
                is Reading.AtEnd, is Reading.Given, is Reading.Received -> return StreamReceive.NotReceiving.AlreadyReading
                // An app holds a gated stream only once its handshake was waited for or its replay accepted, so a receiver
                // never sees unconfirmed bytes; a connection that never completed its handshake has no bytes to give.
                is Reading.Gated ->
                    when (val end = connection.end()) {
                        is EdgeEnd.Ended ->
                            when (end.handshake) {
                                is HandshakeFate.Completed -> now
                                is HandshakeFate.NotCompleted ->
                                    return StreamReceive.NotReceiving.Ended(publicEndOf(end.end).asEnd())
                            }
                        is EdgeEnd.Open -> now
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
                is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Given, is Reading.Received -> InboxBefore.Nothing
            }
        val lane =
            connection.handlers.entering({ it }) {
                unpass(before)
                return StreamReceive.NotReceiving.Ended(endNow().asEnd())
            }
        val inbox = StreamInbox(connection, id, lane, receiver, codes.handlerFailed, replies, before)
        val taken =
            when (from) {
                is ReadInbox -> Reading.Received(from, inbox)
                is Reading.Gated, is Reading.Open, is Reading.AtEnd, is Reading.Given, is Reading.Received -> inbox
            }
        if (!reading.compareAndSet(from, taken)) {
            unpass(before)
            connection.handlers.left()
            return StreamReceive.NotReceiving.AlreadyReading
        }
        // A stop that closed the half before the inbox was there to see did not tell it.
        if (!half.isOpen()) inbox.stopped()
        replies.listen(inbox)
        connection.handToLoop(inbox)
        return StreamReceive.Receiving
    }

    /**
     * A link takes this direction, which no read or receiver used before. An early stream's waits for the handshake first, as its first
     * read does, so a link's pump sees no byte of a replay either; it holds nothing of the stream while it waits.
     */
    suspend fun link(): LinkedStream {
        if (reading.load() is Reading.Gated) {
            // A connection that ended before its handshake completed answers the link with its end, and no bytes.
            confirmed()
            replaySafe()
        }
        val linked = LinkedStream(connection, id)
        if (reading.compareAndSet(Reading.Open, Reading.Linked(linked))) {
            if (half.linked()) return linked
            unlink(linked)
        }
        raise(Raised.LinkAfterUse(id, QuicStreamSide.Read), QuicCloseCircumstance.Ended)
    }

    /** The stream is its callers' again: [linked] has not run, as a direction was not free. What they asked meanwhile is done now. */
    fun unlink(linked: LinkedStream) {
        half.unlinked()
        reading.store(Reading.Open)
        linked.refused()
    }

    /** What [linked] makes of the link that has the stream, or [unlinked] when none does. */
    inline fun <R> linked(
        linked: (LinkedStream) -> R,
        unlinked: () -> R,
    ): R =
        when (val now = reading.load()) {
            is Reading.Linked -> linked(now.stream)
            is Reading.Gated, is Reading.Open, is Reading.AtEnd, is ReadInbox, is StreamInbox, is Reading.Received -> unlinked()
        }

    /** The connection's end as of now, for a stream that can take no receiver because the endpoint stopped. */
    private fun endNow(): QuicConnectionEnd = connection.publicEndNow()

    /** The block that owned this stream returned: a direction not read to its end is stopped. */
    fun complete() {
        val was = reading.load()
        if (was is Reading.Gated || was is Reading.Open || was is ReadInbox) weEnded(End.WeClosed(codes.leftUnread))
        when (val now = was) {
            is Reading.AtEnd, is Reading.Given, is Reading.Received -> Unit
            is Reading.Gated, is Reading.Open -> half.stop(codes.leftUnread)
            is ReadInbox -> {
                half.stop(codes.leftUnread)
                now.letGo()
            }
        }
    }

    /** Whether this direction gives no more: a read answered its end, all of it was read without asking again, or it was stopped. */
    fun readState(): PlainState {
        if (!half.isOpen()) return PlainState.Done
        return when (val now = reading.load()) {
            is Reading.AtEnd, is Reading.Given, is Reading.Received -> PlainState.Done
            is Reading.Gated, is Reading.Open -> PlainState.Open
            is ReadInbox -> now.holdNow().plainState()
        }
    }

    /** How the connection stands once the handshake an early stream waits for completed, or the connection ended. */
    private suspend fun confirmed(): EdgeEnd {
        connection.state.first { it !is ConnectionPhase.Handshaking }
        return connection.end()
    }

    /** A read met the stream's [end]: every read after answers it too. A receiver that took the stream keeps it. */
    fun ended(end: ScopedRead.End): ScopedRead.End {
        when (val now = reading.load()) {
            is Reading.Gated, is Reading.Open, is ReadInbox -> reading.compareAndSet(now, atEnd(end)).let { }
            is Reading.AtEnd, is Reading.Given, is Reading.Received -> Unit
        }
        return end
    }
}

/** A passed deadline, made once. */
internal val DEADLINE_PASSED = DeadlinePassed(0)

/**
 * What a read waiting for [bytes] asks for: all of them, not only what the buffer holds. The loop clamps it to the buffer's room
 * where it drains ([ReadInbox]); after the end the buffer never grows, and what the end holds is judged against the real need,
 * or a held piece of exactly the room would answer a want it can never meet and be asked for again without a wait.
 */
private fun wanting(bytes: Int): ReadWant = ReadWant.frame(bytes)
