@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.StreamResetByPeer
import com.ditchoom.http.h3.StreamResetByUs
import com.ditchoom.http.h3.StreamStoppedByPeer
import com.ditchoom.http.h3.StreamStoppedByUs
import com.ditchoom.http.tell
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.Lent
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.within
import com.ditchoom.outcome.Handle
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ReceivedFrame
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.WaitEnd
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Where
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportStreamCode
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration

// A WebTransport session's data streams (draft-ietf-webtrans-http3-17 §4.2-§4.4) over the core's own directions: values
// are encoded straight into the core's send queue and frames decoded where the core holds them. The wrappers translate
// codes between the application's 32-bit space and HTTP/3's, and answer a session's end where the core would answer a
// stopped or reset stream.

/** A stream the peer opened in a session: both directions, or the receiving one alone. */
@IoDsl
sealed interface WebTransportIncomingStream {
    val id: QuicStreamId
}

/**
 * One stream of a session as the session tracks it while either direction is open: [abandon] is how the session's end
 * reaches it, and each direction says when it is left. Once both are, the session forgets it.
 */
@OptIn(InternalIoApi::class)
@PublishedApi
internal class LiveStream(
    val session: WebTransportSessionCore,
    private val raw: RawStream,
) {
    private val open =
        AtomicInt(
            when (raw) {
                is RawStream.Both -> SEND or RECEIVE
                is RawStream.ReceiveOnly -> RECEIVE
                is RawStream.SendOnly -> SEND
            },
        )

    /** [side] ([SEND], [RECEIVE] or both) is over; the last side to leave takes the stream out of its session. */
    fun left(side: Int) {
        while (true) {
            val now = open.load()
            if (now and side == 0) return
            val next = now and side.inv()
            if (open.compareAndSet(now, next)) {
                if (now and side and SEND != 0) sendOver()
                if (next and (SEND or RECEIVE) == 0) session.streams.forget(this)
                return
            }
        }
    }

    /** Whether a stop now reaches the peer: the receiving direction is open and the peer did not reset it. */
    fun asksPeerToStop(): Boolean = open.load() and (RECEIVE or RESET_MET) == RECEIVE

    /** Whether the peer's reset of the receiving direction, still open, is met now for the first time. */
    fun resetMet(): Boolean {
        while (true) {
            val now = open.load()
            if (now and RECEIVE == 0 || now and RESET_MET != 0) return false
            if (open.compareAndSet(now, now or RESET_MET)) return true
        }
    }

    /** The memory the sending direction's writes keep for reuse: none kept, kept by its sends, or over and kept no more. */
    private sealed interface SendMemory {
        data object None : SendMemory

        class Kept(
            val by: ScopedSends,
        ) : SendMemory

        data object Over : SendMemory
    }

    private val sendMemory = AtomicReference<SendMemory>(SendMemory.None)

    /** [sends] write on the sending direction: they are closed when it is over, however it ends; at once when it is over already. */
    internal fun sendsBy(sends: ScopedSends) {
        if (!sendMemory.compareAndSet(SendMemory.None, SendMemory.Kept(sends))) sends.close()
    }

    /** The sending direction is over: finished, reset, refused by the peer, left by its handler, or ended with its session. */
    private fun sendOver() {
        when (val was = sendMemory.exchange(SendMemory.Over)) {
            is SendMemory.Kept -> was.by.close()
            SendMemory.None, SendMemory.Over -> Unit
        }
    }

    /** Whether [side] ([SEND] or [RECEIVE]) is still open. */
    fun isOpen(side: Int): Boolean = open.load() and side != 0

    /** Resets the sending direction and stops the receiving one with the HTTP/3 [code]. */
    fun abandon(code: Long) {
        val quic = QuicAppErrorCode(code)
        when (raw) {
            is RawStream.Both -> {
                raw.send.reset(quic)
                raw.receive.stop(quic)
            }
            is RawStream.ReceiveOnly -> raw.receive.stop(quic)
            is RawStream.SendOnly -> raw.send.reset(quic)
        }
    }

    /**
     * The block that had the stream threw: each direction still open is reset or stopped with the HTTP/3 [code]. One that this side
     * left already keeps its end, as [sessionEnded] says.
     */
    internal fun cut(code: Long) {
        cutSend(code)
        stopUnread(code)
    }

    /**
     * The block that had the stream was cancelled: what it did not finish is reset with the HTTP/3 [code] as QUIC does it for a stream of its own
     * ([QuicSendSeam.resetUnfinished]: a finish under way stays, and what was written arrives first), and what it did not read is stopped.
     */
    internal fun abandonUnfinished(code: Long) {
        if (isOpen(SEND)) {
            val quic = QuicAppErrorCode(code)
            when (raw) {
                is RawStream.Both -> raw.send.seam.resetUnfinished(quic)
                is RawStream.SendOnly -> raw.send.seam.resetUnfinished(quic)
                is RawStream.ReceiveOnly -> Unit
            }
            left(SEND)
        }
        stopUnread(code)
    }

    /** The sending direction, when it is still open, is reset with the HTTP/3 [code]: what was to be written on it did not all leave. */
    internal fun cutSend(code: Long) {
        if (!isOpen(SEND)) return
        val quic = QuicAppErrorCode(code)
        when (raw) {
            is RawStream.Both -> raw.send.reset(quic)
            is RawStream.SendOnly -> raw.send.reset(quic)
            is RawStream.ReceiveOnly -> Unit
        }
        left(SEND)
    }

    /**
     * The session ended (draft-17 §6): each direction still open is reset or stopped with the HTTP/3 [code]. A direction this
     * side already left is not touched: a sending direction whose FIN was taken has nothing left to abort, and a RESET_STREAM
     * on it would make the peer drop bytes and the FIN it already received. What QUIC took with a finish is delivered.
     */
    fun sessionEnded(code: Long) {
        val quic = QuicAppErrorCode(code)
        val send = isOpen(SEND)
        // A read out now is woken to look once at what QUIC holds for the stream and answers it; only a stream found empty is stopped
        // (a stop drops what QUIC holds). A stream nobody is reading keeps what QUIC holds: the next read takes it, and stops the
        // stream once it holds no more (or the stream's owner leaves).
        val readOut = isOpen(RECEIVE) && reading.load() != 0
        when (raw) {
            is RawStream.Both -> {
                if (send) raw.send.reset(quic)
                if (readOut) raw.receive.seam.stopAfterLooking(quic)
            }
            is RawStream.ReceiveOnly -> if (readOut) raw.receive.seam.stopAfterLooking(quic)
            is RawStream.SendOnly -> if (send) raw.send.reset(quic)
        }
        if (send) sendOver()
    }

    /**
     * Nobody reads this stream any more (the app is done with the session, or with the stream): what it still holds is stopped with [code] and given
     * back. Answers whether it was: false for a stream whose receiving direction was already left.
     */
    fun stopUnread(code: Long): Boolean {
        if (!isOpen(RECEIVE)) return false
        val quic = QuicAppErrorCode(code)
        when (raw) {
            is RawStream.Both -> raw.receive.seam.stop(quic)
            is RawStream.ReceiveOnly -> raw.receive.seam.stop(quic)
            is RawStream.SendOnly -> return false
        }
        left(RECEIVE)
        return true
    }

    /** The stream's id: the one both its directions share. */
    val id: QuicStreamId get() = raw.id

    /** Tells what [make] builds about this stream, as its connection's observer's disclosure decides; with no observer nothing is built. */
    internal inline fun tell(crossinline make: Disclosure.(Where.Stream) -> Fact) = session.tell { make(Where.Stream(it.link, id.id)) }

    // 1 while a read of the receiving direction is out. A read sets it before it looks at the session's state, and the end sets
    // the state before it looks at this, so a read the end missed saw the end.
    private val reading = AtomicInt(0)

    /** A read is about to wait on the receiving direction. */
    fun readBegan() = reading.store(1)

    /** The read that began has come back. */
    fun readEnded() = reading.store(0)

    companion object {
        const val SEND = 1
        const val RECEIVE = 2

        // Beside the open directions: a read met the peer's reset, with bytes kept from before it.
        private const val RESET_MET = 4
    }
}

/** The session's end when it has one, else [otherwise]. */
@PublishedApi
internal inline fun WebTransportSessionCore.endOr(otherwise: () -> WebTransportSessionEnd): WebTransportSessionEnd =
    when (val now = state()) {
        is SessionState.Ended -> now.end
        SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> otherwise()
    }

/** An application code mapped into WebTransport's slice of HTTP/3's code space (draft-17 §4.4). */
internal fun WebTransportAppErrorCode.toQuic(): QuicAppErrorCode = QuicAppErrorCode(WebTransportWire.toHttp3ErrorCode(value.toLong()))

/**
 * The sending direction of a session's stream: the QUIC stream's surface with WebTransport's answers. A call after the
 * session ended answers its end. A stream this side opened owes its header ([HeaderDue.Owed]) until its first send, which
 * carries it in front of the value, in one send: no call sends the header alone but a finish with nothing before it.
 */
@IoDsl
class WebTransportSendStream internal constructor(
    @PublishedApi
    internal val quic: QuicSendSeam,
    @PublishedApi
    internal val live: LiveStream,
    header: HeaderDue.Initial,
) {
    @PublishedApi
    internal val header = AtomicReference<HeaderDue>(header)
    private val full = AtomicReference<FullAnswer>(FullAnswer.NotSeen)

    val id: QuicStreamId get() = quic.id

    /** How long a send waits for the peer's flow control when the call names no other policy. */
    val writePolicy: Deadline get() = quic.writePolicy

    /**
     * Encodes [value] with [encoder] and queues all of it or nothing, as [QuicSendSeam.trySend]: never suspends, never
     * blocks; [value] is not moved. With [SendEnd.Finish] our FIN follows it.
     */
    fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
    ): WebTransportSend =
        trying(end) {
            headed(NotNow.SenderBusy, { it === StreamSend.Queued }, { quic.tryWriteValue(value, encoder, end) }) {
                quic.tryWriteValue(value, headerFirst(it, encoder), end)
            }
        }

    /** [trySend], waiting for room as [policy] allows. */
    suspend inline fun <T> write(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
        policy: Deadline = writePolicy,
    ): WebTransportWrite {
        val written =
            answer(end) {
                headed(NotNow.SenderBusy, { it === StreamWrite.Written }, { quic.writeValue(value, encoder, end, policy) }) {
                    quic.writeValue(value, headerFirst(it, encoder), end, policy)
                }
            }
        if (quic.turnDue()) quic.giveTurn()
        return written
    }

    /**
     * Writes every remaining byte of [bytes], taken in pieces as room appears; [bytes] are read in place and never moved.
     * The stream's first write sends its header with as many of them as one value takes; when they are more, the rest
     * follows as a second write, and [policy]'s deadline applies to each of the two.
     */
    suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd = SendEnd.More,
        policy: Deadline = writePolicy,
    ): WebTransportWrite {
        val written = writePart(bytes, end, policy)
        if (quic.turnDue()) quic.giveTurn()
        return written
    }

    /** [write] for bytes that may be a part of the app's message: it never gives the thread's other coroutines their turn. */
    internal suspend fun writePart(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: Deadline,
    ): WebTransportWrite =
        answer(end) {
            headed(NotNow.SenderBusy, { it === StreamWrite.Written }, { quic.write(bytes, end, policy) }) {
                firstWrite(it, bytes, end, policy)
            }
        }

    /** Queues our FIN after the bytes queued before it, and returns at once, as [trySend] does. */
    fun tryFinish(): WebTransportSend =
        trying(SendEnd.Finish) {
            headed(NotNow.SenderBusy, { it === StreamSend.Queued }, { quic.tryWriteEnd() }) {
                quic.tryWriteValue(it, HeaderOnly, SendEnd.Finish)
            }
        }

    /** Ends this direction: the peer reads everything sent, then the end. */
    suspend fun finish(): WebTransportWrite =
        answer(SendEnd.Finish) {
            headed(NotNow.SenderBusy, { it === StreamWrite.Written }, { quic.writeEnd() }) {
                quic.writeValue(it, HeaderOnly, SendEnd.Finish, writePolicy)
            }
        }

    /** Abandons this direction with the application's [code] (RESET_STREAM). */
    fun reset(code: WebTransportAppErrorCode) {
        if (live.isOpen(LiveStream.SEND)) live.tell { StreamResetByUs(it, code.toQuic(), ResetWhy.ByApplication) }
        quic.reset(code.toQuic())
        live.left(LiveStream.SEND)
    }

    /**
     * Runs [plain] once the header is clear; else claims the header for [first] and is clear after when [took] says the
     * header left with its answer. A call made while another holds the header answers [busy]: one sender at a time.
     */
    @PublishedApi
    internal inline fun <R> headed(
        busy: R,
        took: (R) -> Boolean,
        plain: () -> R,
        first: (HeaderDue.Owed) -> R,
    ): R {
        while (true) {
            when (val now = header.load()) {
                HeaderDue.Clear -> return plain()
                HeaderDue.Placing -> return busy
                is HeaderDue.Owed -> {
                    if (!header.compareAndSet(now, HeaderDue.Placing)) continue
                    try {
                        val answer = first(now)
                        if (took(answer)) header.store(HeaderDue.Clear)
                        return answer
                    } finally {
                        header.compareAndSet(HeaderDue.Placing, now)
                    }
                }
            }
        }
    }

    // The first write, as the header's holder: [bytes] whole behind the header when one value takes them, else the header
    // with the first piece one value takes, then the rest as a plain write. The header is clear once the first value left.
    private suspend fun firstWrite(
        owed: HeaderDue.Owed,
        bytes: ReadBuffer,
        end: SendEnd,
        policy: Deadline,
    ): StreamWrite {
        val whole = quic.writeValue(bytes, SizedHeaderFirst(owed, Bytes), end, policy)
        if (whole !is NeverThis.TooLarge) return whole
        val piece = whole.maxBytes.toIntOrThrow() - owed.bytes
        val first = quic.writeValue(bytes, SizedHeaderFirst(owed, BytesPiece(piece)), SendEnd.More, policy)
        if (first !== StreamWrite.Written) return first
        header.store(HeaderDue.Clear)
        // A view of the rest, so [bytes] stay where the caller left them.
        val rest = bytes.slice(bytes.position() + piece, bytes.remaining() - piece)
        try {
            return when (val written = quic.write(rest, end, policy)) {
                is Gone.DeadlinePassed -> Gone.DeadlinePassed(piece + written.bytesTaken)
                else -> written
            }
        } finally {
            // The view holds a share of the caller's run if it is pooled; the write only borrowed it.
            rest.freeIfNeeded()
        }
    }

    // A try the core refused for good ends the direction; once the session has ended, its end is the answer.
    private inline fun trying(
        end: SendEnd,
        sent: () -> StreamSend,
    ): WebTransportSend {
        when (val now = live.session.state()) {
            is SessionState.Ended -> return WebTransportGone.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        return when (val answer = sent()) {
            StreamSend.Queued -> {
                if (end == SendEnd.Finish) live.left(LiveStream.SEND)
                WebTransportSend.Queued
            }
            is NotNow.WindowFull -> fullAnswer(answer)
            NotNow.SenderBusy -> WebTransportNotNow.SenderBusy
            is NeverThis.TooLarge -> WebTransportNeverThis.TooLarge(answer.neededBytes, answer.maxBytes)
            is Gone.Over -> over(answer)
        }
    }

    /** The direction is over, as the core's [why] says: it leaves the session's live streams. */
    internal fun over(why: Gone.Over): WebTransportGone.Over {
        if (why is Gone.PeerStopped && live.isOpen(LiveStream.SEND)) live.tell { StreamStoppedByPeer(it, why.code) }
        live.left(LiveStream.SEND)
        return when (val now = live.session.state()) {
            is SessionState.Ended -> WebTransportGone.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining ->
                when (why) {
                    Gone.Finished -> WebTransportGone.Finished
                    is Gone.PeerStopped -> WebTransportGone.PeerStopped(WebTransportWire.decodeStreamCode(why.code.value))
                    is Gone.ConnectionEnded ->
                        WebTransportGone.SessionEnded(WebTransportSessionEnd.ConnectionEnded(why.end))
                }
        }
    }

    // The core answers want of room with one object per stream; so does this stream, made at the first.
    private fun fullAnswer(core: NotNow.WindowFull): WebTransportNotNow.WindowFull {
        when (val seen = full.load()) {
            is FullAnswer.Seen -> return seen.answer
            FullAnswer.NotSeen -> Unit
        }
        val made = WebTransportNotNow.WindowFull(core, this)
        return if (full.compareAndSet(FullAnswer.NotSeen, FullAnswer.Seen(made))) made else (full.load() as FullAnswer.Seen).answer
    }

    // A write the core refused ends the direction, save one refused for another call's write or as too large; once the
    // session has ended, its end is the answer.
    @PublishedApi
    internal suspend inline fun answer(
        end: SendEnd,
        write: () -> StreamWrite,
    ): WebTransportWrite {
        // The session's end reset the direction: the end is the answer, whether or not the core would still take bytes.
        when (val now = live.session.state()) {
            is SessionState.Ended -> return WebTransportGone.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        val written =
            try {
                write()
            } catch (closed: QuicStreamClosedException) {
                return WebTransportGone.SessionEnded(live.session.endOr { throw closed })
            }
        return when (written) {
            StreamWrite.Written -> {
                if (end == SendEnd.Finish) live.left(LiveStream.SEND)
                WebTransportWrite.Written
            }
            is StreamWrite.NotWritten -> {
                when (written) {
                    is NotNow, is NeverThis -> Unit
                    is Gone -> live.left(LiveStream.SEND)
                }
                refused(written)
            }
        }
    }

    @PublishedApi
    internal fun refused(written: StreamWrite.NotWritten): WebTransportWrite.NotWritten =
        when (val now = live.session.state()) {
            is SessionState.Ended -> WebTransportGone.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining ->
                when (written) {
                    Gone.Finished -> WebTransportGone.Finished
                    NotNow.SenderBusy -> WebTransportNotNow.SenderBusy
                    is NeverThis.TooLarge -> WebTransportNeverThis.TooLarge(written.neededBytes, written.maxBytes)
                    is Gone.PeerStopped ->
                        WebTransportGone.PeerStopped(WebTransportWire.decodeStreamCode(written.code.value))
                    is Gone.ConnectionEnded ->
                        WebTransportGone.SessionEnded(WebTransportSessionEnd.ConnectionEnded(written.end))
                    is Gone.DeadlinePassed -> WebTransportGone.DeadlinePassed(written.bytesTaken)
                }
        }

    private sealed interface FullAnswer {
        data object NotSeen : FullAnswer

        class Seen(
            val answer: WebTransportNotNow.WindowFull,
        ) : FullAnswer
    }
}

/** [WebTransportSendStream.trySend] of [bytes] whole, read in place and never moved. */
fun WebTransportSendStream.trySend(
    bytes: ReadBuffer,
    end: SendEnd = SendEnd.More,
): WebTransportSend = trySend(bytes, Bytes, end)

/**
 * [WebTransportSendStream.write] of the lent bytes of a read, in place, as an echo or a proxy does (`readEach { send.write(this) }`):
 * every remaining byte of [lent], moved past, with no copy of this function's own. They are still lent: valid only while the
 * read's block runs.
 */
@OptIn(InternalIoApi::class)
suspend fun <S : WebTransportSendStream> S.write(
    lent: Lent,
    end: SendEnd = SendEnd.More,
    policy: Deadline = writePolicy,
): WebTransportWrite = write(lent.unguarded(), end, policy)

/** The receiving direction of a session's stream. A read after the session ended answers its end. */
@IoDsl
@Handle
class WebTransportReceiveStream internal constructor(
    @PublishedApi
    internal val quic: QuicReadSeam,
    @PublishedApi
    internal val live: LiveStream,
) : WebTransportIncomingStream {
    override val id: QuicStreamId get() = quic.id

    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: Deadline get() = quic.readPolicy

    /**
     * A read that keeps what the block leaves: the next bytes once the stream has [atLeast] of them in one piece, held until
     * [readKept], or the [WebTransportRead.NoData] that says why none came. A reset with `WT_SESSION_GONE` says the session
     * ended and its end may still be on its way (the CONNECT stream's capsule): the read answers the session's end, waiting
     * for it until [until] too; none by then, the reset itself.
     */
    internal suspend fun readNextKeeping(
        until: WaitEnd,
        atLeast: ReadAtLeast,
    ): Any {
        // The steps of a read, here and in no function of their own: what an inlined one takes is spilled beside what it is given.
        live.readBegan()
        val none =
            try {
                val ended = live.session.state() as? SessionState.Ended
                // After the session's end what QUIC already holds is still read: the stream's bytes and its end come before the session's.
                val got =
                    try {
                        quic.readNextKeeping(if (ended == null) until else WaitEnd.of(Duration.ZERO, quic.clock), atLeast)
                    } catch (closed: QuicStreamClosedException) {
                        live.left(LiveStream.RECEIVE)
                        return WebTransportRead.End.SessionEnded(live.session.endOr { throw closed })
                    }
                if (got is ReadBuffer) return got
                if (ended != null && got === ScopedRead.DeadlinePassed) return goneWithNothingHeld(ended)
                noData(got as ScopedRead.NoData)
            } finally {
                live.readEnded()
            }
        return if (none is WebTransportRead.End.PeerReset && none.code === WebTransportStreamCode.SessionGone) {
            sessionEndOr(none, until)
        } else {
            none
        }
    }

    private suspend fun sessionEndOr(
        reset: WebTransportRead.End.PeerReset,
        until: WaitEnd,
    ): WebTransportRead.NoData =
        live.session.table.link.clock.within<WebTransportRead.NoData>(until.left(quic.clock), { reset }) {
            WebTransportRead.End.SessionEnded(live.session.awaitEnd())
        }

    /** [readNextKeeping]'s block is done with [bytes]: the stream keeps what is left after their position. */
    internal fun readKept(bytes: ReadBuffer) = quic.readKept(bytes)

    /** The session ended and the stream holds nothing more: it is stopped with `WT_SESSION_GONE`, and the read answers the end. */
    @PublishedApi
    internal fun goneWithNothingHeld(ended: SessionState.Ended): WebTransportRead.NoData {
        if (live.isOpen(LiveStream.RECEIVE)) {
            quic.stop(QuicAppErrorCode(WebTransportWire.WT_SESSION_GONE))
            live.left(LiveStream.RECEIVE)
        }
        return WebTransportRead.End.SessionEnded(ended.end)
    }

    /** What [read] is inlined over: its block is done with [bytes]. */
    @PublishedApi
    internal fun readDone(bytes: ReadBuffer) = quic.readDone(bytes)

    /** What [receive] is inlined over when the core refused a read of a stopped stream: the session's end, else [closed]. */
    @PublishedApi
    internal fun closed(closed: QuicStreamClosedException): WebTransportRead.NoData =
        WebTransportRead.End.SessionEnded(live.session.endOr { throw closed })

    /** What [receive] is inlined over: its block is done with the frame the core answered. */
    @PublishedApi
    internal fun receiveDone() = quic.receiveDone()

    /** Reads no more and asks the peer to stop sending, with the application's [code] (STOP_SENDING). */
    fun stop(code: WebTransportAppErrorCode) {
        if (live.asksPeerToStop()) live.tell { StreamStoppedByUs(it, code.toQuic(), ResetWhy.ByApplication) }
        quic.stop(code.toQuic())
        live.left(LiveStream.RECEIVE)
    }

    companion object {
        /** A read that waits for nothing: what the stream holds now, else [ScopedRead.DeadlinePassed]. */
        @PublishedApi
        internal val NOW: Deadline = Deadline.Within(kotlin.time.Duration.ZERO)
    }

    @PublishedApi
    internal fun noData(why: ScopedRead.NoData): WebTransportRead.NoData =
        when (why) {
            ScopedRead.DeadlinePassed -> WebTransportRead.DeadlinePassed
            // The peer sends no more, and the stream keeps bytes for a smaller read: the direction stays open, so that whoever is done with
            // it (a stop, its handler's return, the session's end) stops the stream, which lets them go.
            is ScopedRead.EndedShort -> endAs(why.end)
            is ScopedRead.End -> endAs(why).also { live.left(LiveStream.RECEIVE) }
            is ScopedRead.Broken -> {
                live.left(LiveStream.RECEIVE)
                WebTransportRead.Broken(why.failure)
            }
        }

    /** The peer's [end] of the stream as the session's reader is told it; a reset is told to the observer the first time it is met. */
    private fun endAs(end: ScopedRead.End): WebTransportRead.End =
        when (end) {
            ScopedRead.End.PeerFinished -> WebTransportRead.End.PeerFinished
            is ScopedRead.End.PeerReset -> {
                if (live.resetMet()) live.tell { StreamResetByPeer(it, end.code) }
                WebTransportRead.End.PeerReset(WebTransportWire.decodeStreamCode(end.code.value))
            }
            is ScopedRead.End.ConnectionEnded ->
                WebTransportRead.End.SessionEnded(live.session.endOr { WebTransportSessionEnd.ConnectionEnded(end.end) })
        }
}

/**
 * Waits for the stream's next bytes and runs [block] on them, as the core's `read`: the bytes are [block]'s receiver, lent
 * guarded as every read's are (valid only while [block] runs; a use after throws [com.ditchoom.io.LentAfterScope], and
 * [Lent.copy] keeps them), and bytes it leaves unread are dropped.
 *
 * ```
 * stream.receive.read { readInt() }
 * ```
 */
@OptIn(ExperimentalContracts::class, InternalIoApi::class)
suspend inline fun <R> WebTransportReceiveStream.read(
    policy: Deadline = readPolicy,
    block: Lent.() -> R,
): WebTransportRead<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    // The steps of a read, here and not in a function of their own: a call of one is a suspend function, a continuation allocated per read.
    // WebTransportEndReadLincheckTest runs this function as it is.
    live.readBegan()
    val ended = live.session.state()
    val got =
        try {
            quic.readNext(if (ended is SessionState.Ended) WebTransportReceiveStream.NOW else policy)
        } catch (stopped: QuicStreamClosedException) {
            live.left(LiveStream.RECEIVE)
            return WebTransportRead.noData(closed(stopped))
        } finally {
            live.readEnded()
        }
    if (got !is ReadBuffer) {
        val none = got as ScopedRead.NoData
        return WebTransportRead.noData(
            if (ended is SessionState.Ended && none === ScopedRead.DeadlinePassed) goneWithNothingHeld(ended) else noData(none),
        )
    }
    val lease = Leases.lend(got, Leases.stripe())
    return try {
        WebTransportRead.data(Lent(lease).block())
    } finally {
        Leases.end(lease)
        readDone(got)
    }
}

/**
 * [read] again and again until the stream gives no more, and answers why: the [WebTransportRead.NoData] it came to. It waits as
 * long as the stream is open; with a bounded [policy], a wait that passes it answers [WebTransportRead.DeadlinePassed], and the
 * stream can still be read.
 *
 * ```
 * val end = stream.receive.readEach { readInto(out) }
 * ```
 */
suspend inline fun WebTransportReceiveStream.readEach(
    policy: Deadline = Deadline.UntilClosed,
    block: Lent.() -> Unit,
): WebTransportRead.NoData {
    while (true) read(policy, block).fold({ }, { return it })
}

/**
 * Waits for the stream's next whole frame, as [framing] finds its end, decodes it with [decoder] in place and runs [block]
 * on the value while the stream still holds the frame's bytes, as the core's `receive`: a value that is a view of them is
 * valid here and only here. The frame is held in one piece up to [maxFrameBytes]; a frame the core refuses is
 * [WebTransportRead.Broken], and the stream gives no more.
 */
suspend inline fun <T, R> WebTransportReceiveStream.read(
    decoder: Decoder<T>,
    framing: FrameDetector,
    maxFrameBytes: ByteCount,
    policy: Deadline = readPolicy,
    block: (T) -> R,
): WebTransportRead<R> {
    live.readBegan()
    try {
        val ended = live.session.state() as? SessionState.Ended
        val got =
            try {
                quic.receiveNext(
                    decoder,
                    framing,
                    maxFrameBytes,
                    WaitEnd.of(if (ended == null) policy.toDuration() else Duration.ZERO, quic.clock),
                )
            } catch (stopped: QuicStreamClosedException) {
                live.left(LiveStream.RECEIVE)
                return WebTransportRead.noData(closed(stopped))
            }
        when (got) {
            is ScopedRead.NoData ->
                return WebTransportRead.noData(
                    if (ended != null && got === ScopedRead.DeadlinePassed) goneWithNothingHeld(ended) else noData(got),
                )
            is ReceivedFrame ->
                try {
                    return WebTransportRead.data(block(got.value))
                } finally {
                    receiveDone()
                }
        }
    } finally {
        live.readEnded()
    }
}

/** The stream's next whole frame as an owned value of [codec], which finds the frame's end too; see [receive]. */
suspend inline fun <T, C> WebTransportReceiveStream.read(
    codec: C,
    maxFrameBytes: ByteCount,
    policy: Deadline = readPolicy,
): WebTransportRead<T> where C : Decoder<T>, C : FrameDetector = read(codec, codec, maxFrameBytes, policy) { it }

/**
 * [receive] again and again until the stream gives no more, and answers why. The value is a decoded message, so [block] takes
 * it as a parameter, not a receiver.
 */
suspend inline fun <T, R> WebTransportReceiveStream.readEach(
    decoder: Decoder<T>,
    framing: FrameDetector,
    maxFrameBytes: ByteCount,
    policy: Deadline = Deadline.UntilClosed,
    block: (T) -> R,
): WebTransportRead.NoData {
    while (true) read(decoder, framing, maxFrameBytes, policy, block).fold({ }, { return it })
}

/**
 * A bidirectional stream of a session, and the scope of its block: both a reader and a sender, so inside
 * `session.openStream { }` every read and send verb is called on the stream itself, and its two directions stay reachable as
 * [send] and [receive].
 *
 * ```
 * session.openStream { send(request, Codec, SendEnd.Finish); readEach { readInto(out) } }
 * ```
 *
 * A stream answers in WebTransport's own types ([WebTransportWrite], [WebTransportRead]), which name the session's end where
 * a QUIC stream would name the connection's.
 */
@IoDsl
@Handle
class WebTransportStream internal constructor(
    val send: WebTransportSendStream,
    val receive: WebTransportReceiveStream,
) : WebTransportIncomingStream {
    override val id: QuicStreamId get() = receive.id

    /** How long a send waits for the peer's flow control when the call names no other policy. */
    val writePolicy: Deadline get() = send.writePolicy

    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: Deadline get() = receive.readPolicy

    /** [WebTransportSendStream.trySend] on the sending direction. */
    fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
    ): WebTransportSend = send.trySend(value, encoder, end)

    /** [WebTransportSendStream.trySend] of [bytes] whole. */
    fun trySend(
        bytes: ReadBuffer,
        end: SendEnd = SendEnd.More,
    ): WebTransportSend = send.trySend(bytes, end)

    /** [WebTransportSendStream.send] on the sending direction. */
    suspend inline fun <T> write(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
        policy: Deadline = writePolicy,
    ): WebTransportWrite = send.write(value, encoder, end, policy)

    /** [WebTransportSendStream.write] on the sending direction. */
    suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd = SendEnd.More,
        policy: Deadline = writePolicy,
    ): WebTransportWrite = send.write(bytes, end, policy)

    /** [WebTransportSendStream.write] of the lent bytes of a read in place: an echo is `readEach { write(this) }`. */
    suspend fun write(
        lent: Lent,
        end: SendEnd = SendEnd.More,
        policy: Deadline = writePolicy,
    ): WebTransportWrite = send.write(lent, end, policy)

    /** [WebTransportSendStream.tryFinish] on the sending direction. */
    fun tryFinish(): WebTransportSend = send.tryFinish()

    /** Ends the sending direction after the sends made before it, as [WebTransportSendStream.finish] does. */
    suspend fun finish(): WebTransportWrite = send.finish()

    /** Abandons the sending direction with [code], as [WebTransportSendStream.reset] does. */
    fun reset(code: WebTransportAppErrorCode) = send.reset(code)

    /** Reads no more and asks the peer to stop sending, with [code], as [WebTransportReceiveStream.stop] does. */
    fun stop(code: WebTransportAppErrorCode) = receive.stop(code)
}

/** [read] on the stream's receiving direction. */
suspend inline fun <R> WebTransportStream.read(
    policy: Deadline = readPolicy,
    block: Lent.() -> R,
): WebTransportRead<R> = receive.read(policy, block)

/** [readEach] on the stream's receiving direction. */
suspend inline fun WebTransportStream.readEach(
    policy: Deadline = Deadline.UntilClosed,
    block: Lent.() -> Unit,
): WebTransportRead.NoData = receive.readEach(policy, block)

/** [receive] on the stream's receiving direction. */
suspend inline fun <T, R> WebTransportStream.read(
    decoder: Decoder<T>,
    framing: FrameDetector,
    maxFrameBytes: ByteCount,
    policy: Deadline = readPolicy,
    block: (T) -> R,
): WebTransportRead<R> = receive.read(decoder, framing, maxFrameBytes, policy, block)

/** [receive] of an owned value on the stream's receiving direction. */
suspend inline fun <T, C> WebTransportStream.read(
    codec: C,
    maxFrameBytes: ByteCount,
    policy: Deadline = readPolicy,
): WebTransportRead<T> where C : Decoder<T>, C : FrameDetector = receive.read(codec, maxFrameBytes, policy)

/** [receiveEach] on the stream's receiving direction. */
suspend inline fun <T, R> WebTransportStream.readEach(
    decoder: Decoder<T>,
    framing: FrameDetector,
    maxFrameBytes: ByteCount,
    policy: Deadline = Deadline.UntilClosed,
    block: (T) -> R,
): WebTransportRead.NoData = receive.readEach(decoder, framing, maxFrameBytes, policy, block)
