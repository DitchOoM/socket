@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.http3.codec.WebTransportErrorCode
import com.ditchoom.socket.http3.codec.WebTransportWire
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStreamClosedException
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// A WebTransport session's data streams (draft-ietf-webtrans-http3-17 §4.2-§4.4) over the core's own directions: values
// are encoded straight into the core's send queue and frames decoded where the core holds them. The wrappers translate
// codes between the application's 32-bit space and HTTP/3's, and answer a session's end where the core would answer a
// stopped or reset stream.

/** A stream the peer opened in a session: both directions, or the receiving one alone. */
internal sealed interface WebTransportIncomingStream {
    val id: QuicStreamId
}

/**
 * One stream of a session as the session tracks it while either direction is open: [abandon] is how the session's end
 * reaches it, and each direction says when it is left. Once both are, the session forgets it.
 */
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
                if (next == 0) session.streams.forget(this)
                return
            }
        }
    }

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

    companion object {
        const val SEND = 1
        const val RECEIVE = 2
    }
}

/** The session's end when it has one, else [otherwise]. */
internal inline fun WebTransportSessionCore.endOr(otherwise: () -> WebTransportSessionEnd): WebTransportSessionEnd =
    when (val now = state()) {
        is SessionState.Ended -> now.end
        SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> otherwise()
    }

/** An application code mapped into WebTransport's slice of HTTP/3's code space (draft-17 §4.4). */
internal fun WebTransportErrorCode.toQuic(): QuicAppErrorCode = QuicAppErrorCode(WebTransportWire.toHttp3ErrorCode(value.toLong()))

/**
 * The sending direction of a session's stream: the QUIC stream's surface with WebTransport's answers. A call after the
 * session ended answers its end. A stream this side opened owes its header ([HeaderDue.Owed]) until its first send, which
 * carries it in front of the value, in one send: no call sends the header alone but a finish with nothing before it.
 */
internal class WebTransportSendStream(
    internal val quic: QuicSendStream,
    internal val live: LiveStream,
    header: HeaderDue.Initial,
) {
    internal val header = AtomicReference<HeaderDue>(header)
    private val full = AtomicReference<FullAnswer>(FullAnswer.NotSeen)

    val id: QuicStreamId get() = quic.id

    /** How long a send waits for the peer's flow control when the call names no other policy. */
    val writePolicy: WritePolicy get() = quic.writePolicy

    /**
     * Encodes [value] with [encoder] and queues all of it or nothing, as [QuicSendStream.trySend]: never suspends, never
     * blocks; [value] is not moved. With [SendEnd.Finish] our FIN follows it.
     */
    fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
    ): WebTransportSend =
        trying(end) {
            headed(StreamSend.NotSent.SenderBusy, { it === StreamSend.Sent }, { quic.trySend(value, encoder, end) }) {
                quic.trySend(value, HeaderFirst(it, encoder), end)
            }
        }

    /** [trySend], waiting for room as [policy] allows. */
    suspend inline fun <T> send(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd = SendEnd.More,
        policy: WritePolicy = writePolicy,
    ): WebTransportWrite =
        answer(end) {
            headed(StreamWrite.NotWritten.SenderBusy, { it === StreamWrite.Written }, { quic.send(value, encoder, end, policy) }) {
                quic.send(value, HeaderFirst(it, encoder), end, policy)
            }
        }

    /**
     * Writes every remaining byte of [bytes], taken in pieces as room appears; [bytes] are read in place and never moved.
     * The stream's first write sends its header with as many of them as one value takes.
     */
    suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd = SendEnd.More,
        policy: WritePolicy = writePolicy,
    ): WebTransportWrite =
        answer(end) {
            headed(StreamWrite.NotWritten.SenderBusy, { it === StreamWrite.Written }, { quic.write(bytes, end, policy) }) {
                firstWrite(it, bytes, end, policy)
            }
        }

    /** Queues our FIN after the bytes queued before it, and returns at once, as [trySend] does. */
    fun tryFinish(): WebTransportSend =
        trying(SendEnd.Finish) {
            headed(StreamSend.NotSent.SenderBusy, { it === StreamSend.Sent }, { quic.tryFinish() }) {
                quic.trySend(it, HeaderOnly, SendEnd.Finish)
            }
        }

    /** Ends this direction: the peer reads everything sent, then the end. */
    suspend fun finish(): WebTransportWrite =
        answer(SendEnd.Finish) {
            headed(StreamWrite.NotWritten.SenderBusy, { it === StreamWrite.Written }, { quic.finish() }) {
                quic.send(it, HeaderOnly, SendEnd.Finish, writePolicy)
            }
        }

    /** Abandons this direction with the application's [code] (RESET_STREAM). */
    fun reset(code: WebTransportErrorCode) {
        quic.reset(code.toQuic())
        live.left(LiveStream.SEND)
    }

    /**
     * Runs [plain] once the header is clear; else claims the header for [first] and is clear after when [took] says the
     * header left with its answer. A call made while another holds the header answers [busy]: one sender at a time.
     */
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
        policy: WritePolicy,
    ): StreamWrite {
        val whole = quic.send(bytes, HeaderFirst(owed, Bytes), end, policy)
        if (whole !is StreamWrite.NotWritten.TooLarge) return whole
        val piece = whole.maxBytes - owed.bytes
        val first = quic.send(bytes, HeaderFirst(owed, BytesPiece(piece)), SendEnd.More, policy)
        if (first !== StreamWrite.Written) return first
        header.store(HeaderDue.Clear)
        // A view of the rest, so [bytes] stay where the caller left them.
        val rest = bytes.slice()
        rest.position(piece)
        return when (val written = quic.write(rest, end, policy)) {
            is StreamWrite.NotWritten.DeadlinePassed -> StreamWrite.NotWritten.DeadlinePassed(piece + written.bytesTaken)
            else -> written
        }
    }

    // A try the core refused for good ends the direction; once the session has ended, its end is the answer.
    private inline fun trying(
        end: SendEnd,
        sent: () -> StreamSend,
    ): WebTransportSend {
        when (val now = live.session.state()) {
            is SessionState.Ended -> return WebTransportSend.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        return when (val answer = sent()) {
            StreamSend.Sent -> {
                if (end == SendEnd.Finish) live.left(LiveStream.SEND)
                WebTransportSend.Sent
            }
            is StreamSend.NotSent.WindowFull -> fullAnswer(answer)
            StreamSend.NotSent.SenderBusy -> WebTransportSend.SenderBusy
            is StreamSend.NotSent.TooLarge -> WebTransportSend.TooLarge(answer.neededBytes, answer.maxBytes)
            is StreamSend.NotSent.Over -> over(answer)
        }
    }

    /** The direction is over, as the core's [why] says: it leaves the session's live streams. */
    internal fun over(why: StreamSend.NotSent.Over): WebTransportSend.Over {
        live.left(LiveStream.SEND)
        return when (val now = live.session.state()) {
            is SessionState.Ended -> WebTransportSend.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining ->
                when (why) {
                    StreamSend.NotSent.Finished -> WebTransportSend.Finished
                    is StreamSend.NotSent.PeerStopped -> WebTransportSend.PeerStopped(WebTransportWire.decodeStreamCode(why.code.value))
                    is StreamSend.NotSent.ConnectionEnded ->
                        WebTransportSend.SessionEnded(WebTransportSessionEnd.ConnectionEnded(why.end))
                }
        }
    }

    // The core answers want of room with one object per stream; so does this stream, made at the first.
    private fun fullAnswer(core: StreamSend.NotSent.WindowFull): WebTransportSend.WindowFull {
        when (val seen = full.load()) {
            is FullAnswer.Seen -> return seen.answer
            FullAnswer.NotSeen -> Unit
        }
        val made = WebTransportSend.WindowFull(core, this)
        return if (full.compareAndSet(FullAnswer.NotSeen, FullAnswer.Seen(made))) made else (full.load() as FullAnswer.Seen).answer
    }

    // A write the core refused ends the direction, save one refused for another call's write or as too large; once the
    // session has ended, its end is the answer.
    internal suspend inline fun answer(
        end: SendEnd,
        write: () -> StreamWrite,
    ): WebTransportWrite {
        // The session's end reset the direction: the end is the answer, whether or not the core would still take bytes.
        when (val now = live.session.state()) {
            is SessionState.Ended -> return WebTransportWrite.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        val written =
            try {
                write()
            } catch (closed: QuicStreamClosedException) {
                return WebTransportWrite.SessionEnded(live.session.endOr { throw closed })
            }
        return when (written) {
            StreamWrite.Written -> {
                if (end == SendEnd.Finish) live.left(LiveStream.SEND)
                WebTransportWrite.Written
            }
            is StreamWrite.NotWritten -> {
                when (written) {
                    StreamWrite.NotWritten.SenderBusy, is StreamWrite.NotWritten.TooLarge -> Unit
                    else -> live.left(LiveStream.SEND)
                }
                refused(written)
            }
        }
    }

    internal fun refused(written: StreamWrite.NotWritten): WebTransportWrite.NotWritten =
        when (val now = live.session.state()) {
            is SessionState.Ended -> WebTransportWrite.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining ->
                when (written) {
                    StreamWrite.NotWritten.Finished -> WebTransportWrite.Finished
                    StreamWrite.NotWritten.SenderBusy -> WebTransportWrite.SenderBusy
                    is StreamWrite.NotWritten.TooLarge -> WebTransportWrite.TooLarge(written.neededBytes, written.maxBytes)
                    is StreamWrite.NotWritten.PeerStopped ->
                        WebTransportWrite.PeerStopped(WebTransportWire.decodeStreamCode(written.code.value))
                    is StreamWrite.NotWritten.ConnectionEnded ->
                        WebTransportWrite.SessionEnded(WebTransportSessionEnd.ConnectionEnded(written.end))
                    is StreamWrite.NotWritten.DeadlinePassed -> WebTransportWrite.DeadlinePassed(written.bytesTaken)
                }
        }

    private sealed interface FullAnswer {
        data object NotSeen : FullAnswer

        class Seen(
            val answer: WebTransportSend.WindowFull,
        ) : FullAnswer
    }
}

/** [WebTransportSendStream.trySend] of [bytes] whole, read in place and never moved. */
internal fun WebTransportSendStream.trySend(
    bytes: ReadBuffer,
    end: SendEnd = SendEnd.More,
): WebTransportSend = trySend(bytes, Bytes, end)

/** The receiving direction of a session's stream. A read after the session ended answers its end. */
internal class WebTransportReceiveStream(
    internal val quic: QuicReceiveStream,
    internal val live: LiveStream,
) : WebTransportIncomingStream {
    override val id: QuicStreamId get() = quic.id

    /** How long a read waits for bytes when the call names no other policy. */
    val readPolicy: ReadPolicy get() = quic.readPolicy

    /**
     * What [read] is inlined over: the [ReadBuffer] the next bytes are in, which [read] hands to [readDone], or the
     * [WebTransportRead.NoData] that says why none came, answered as a plain reference so no read allocates for it.
     */
    suspend fun readNext(policy: ReadPolicy): Any {
        when (val now = live.session.state()) {
            is SessionState.Ended -> return WebTransportRead.End.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        val got =
            try {
                quic.readNext(policy)
            } catch (closed: QuicStreamClosedException) {
                return WebTransportRead.End.SessionEnded(live.session.endOr { throw closed })
            }
        return if (got is ReadBuffer) got else noData(got as ScopedRead.NoData)
    }

    /** What [read] is inlined over: its block is done with [bytes]. */
    fun readDone(bytes: ReadBuffer) = quic.readDone(bytes)

    /**
     * What [receive] is inlined over, once the core answered [got] for the next frame: the [WebTransportRead.NoData] that
     * says why there is none, or the frame's value, made [WebTransportRead.Kept] when it is itself a
     * [WebTransportRead.NoData] or [WebTransportRead.Kept]. Not a suspend call, so a receive allocates no frame of its own.
     */
    fun frameOf(got: Any): Any? {
        if (got is ScopedRead.NoData) return noData(got)
        val value = if (got is ScopedRead<*>) got.fold({ it }, { it }) else got
        return if (value is WebTransportRead.NoData || value is WebTransportRead.Kept) WebTransportRead.Kept(value) else value
    }

    /** What [receive] is inlined over when the core refused a read of a stopped stream: the session's end, else [closed]. */
    fun closed(closed: QuicStreamClosedException): WebTransportRead.NoData =
        WebTransportRead.End.SessionEnded(live.session.endOr { throw closed })

    /** What [receive] is inlined over: its block is done with the frame the core answered. */
    fun receiveDone() = quic.receiveDone()

    /** Reads no more and asks the peer to stop sending, with the application's [code] (STOP_SENDING). */
    fun stop(code: WebTransportErrorCode) {
        quic.stop(code.toQuic())
        live.left(LiveStream.RECEIVE)
    }

    internal fun noData(why: ScopedRead.NoData): WebTransportRead.NoData =
        when (why) {
            ScopedRead.DeadlinePassed -> WebTransportRead.DeadlinePassed
            is ScopedRead.End -> {
                live.left(LiveStream.RECEIVE)
                when (why) {
                    ScopedRead.End.PeerFinished -> WebTransportRead.End.PeerFinished
                    is ScopedRead.End.PeerReset -> WebTransportRead.End.PeerReset(WebTransportWire.decodeStreamCode(why.code.value))
                    is ScopedRead.End.ConnectionEnded ->
                        WebTransportRead.End.SessionEnded(live.session.endOr { WebTransportSessionEnd.ConnectionEnded(why.end) })
                }
            }
            is ScopedRead.Broken -> {
                live.left(LiveStream.RECEIVE)
                WebTransportRead.Broken(why.failure)
            }
        }
}

/**
 * Waits for the stream's next bytes and runs [block] on them, as the core's `read`: the buffer is the stream's own, valid
 * only while [block] runs, and bytes it leaves unread are dropped.
 */
internal suspend inline fun <R> WebTransportReceiveStream.read(
    policy: ReadPolicy = readPolicy,
    block: (ReadBuffer) -> R,
): WebTransportRead<R> {
    val got = readNext(policy)
    if (got !is ReadBuffer) return WebTransportRead.noData(got as WebTransportRead.NoData)
    return try {
        WebTransportRead.data(block(got))
    } finally {
        readDone(got)
    }
}

/**
 * Waits for the stream's next whole frame, as [framing] finds its end, decodes it with [decoder] in place and runs [block]
 * on the value while the stream still holds the frame's bytes, as the core's `receive`: a value that is a view of them is
 * valid here and only here. The frame is held in one piece up to [maxFrameBytes]; a frame the core refuses is
 * [WebTransportRead.Broken], and the stream gives no more.
 */
internal suspend inline fun <T, R> WebTransportReceiveStream.receive(
    decoder: Decoder<T>,
    framing: FrameDetector,
    maxFrameBytes: Int,
    policy: ReadPolicy = readPolicy,
    block: (T) -> R,
): WebTransportRead<R> {
    when (val now = live.session.state()) {
        is SessionState.Ended -> return WebTransportRead.noData(WebTransportRead.End.SessionEnded(now.end))
        SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
    }
    val got =
        try {
            frameOf(quic.receiveNext(decoder, framing, maxFrameBytes, policy))
        } catch (stopped: QuicStreamClosedException) {
            return WebTransportRead.noData(closed(stopped))
        }
    if (got is WebTransportRead.NoData) return WebTransportRead.noData(got)
    try {
        @Suppress("UNCHECKED_CAST")
        return WebTransportRead.data(block((if (got is WebTransportRead.Kept) got.value else got) as T))
    } finally {
        receiveDone()
    }
}

/** The stream's next whole frame as an owned value of [codec], which finds the frame's end too; see [receive]. */
internal suspend inline fun <T> WebTransportReceiveStream.receive(
    codec: Codec<T>,
    maxFrameBytes: Int,
    policy: ReadPolicy = readPolicy,
): WebTransportRead<T> = receive(codec, codec, maxFrameBytes, policy) { it }

/** A [ViewCodec]'s value is a view of the stream's bytes, which are the stream's again once the read returns. */
@Deprecated("A view does not outlive the read: use receive(decoder, framing, maxFrameBytes) { }", level = DeprecationLevel.ERROR)
internal suspend fun <T> WebTransportReceiveStream.receive(
    codec: ViewCodec<T>,
    maxFrameBytes: Int,
    policy: ReadPolicy = readPolicy,
): WebTransportRead<T> = receive(codec, codec, maxFrameBytes, policy) { it }

/** A bidirectional stream of a session: its two directions, each used on its own. */
internal class WebTransportStream(
    val send: WebTransportSendStream,
    val receive: WebTransportReceiveStream,
) : WebTransportIncomingStream {
    override val id: QuicStreamId get() = receive.id

    operator fun component1(): WebTransportSendStream = send

    operator fun component2(): WebTransportReceiveStream = receive
}
