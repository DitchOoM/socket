@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.http3.codec.VarIntCodec
import com.ditchoom.socket.http3.codec.WebTransportWire
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.StreamOpen
import com.ditchoom.socket.quic.trySend
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Who handles the streams the peer opens in a session. */
internal sealed interface StreamHandling {
    /** No one yet: a stream that arrives is held until a handler is registered or the session ends. */
    data object NotYet : StreamHandling

    /** [handler] runs for each, inside the stream's routing handler on the connection's handler lane. */
    class Handling(
        val handler: suspend (WebTransportIncomingStream) -> Unit,
    ) : StreamHandling
}

/** What taking a stream into a session came to. */
internal sealed interface StreamAdoption {
    /** The session tracks [stream] until both its directions are left or the session ends. */
    class Adopted(
        val stream: LiveStream,
    ) : StreamAdoption

    /** The session had ended, as [end] says: the stream was reset and stopped with `WT_SESSION_GONE`. */
    class SessionEnded(
        val end: WebTransportSessionEnd,
    ) : StreamAdoption
}

/**
 * A session's data streams, lock-free: the live ones (so the session's end reaches every one, draft-17 §6), who handles
 * the peer's, and how many handlers run. Every change goes by compare-and-set; the end closes the set in one exchange, so a
 * stream taken in after it is reset by the taker, never missed.
 */
internal class WebTransportSessionStreams(
    private val session: WebTransportSessionCore,
) {
    private val live = AtomicReference<Live>(Live.Open(emptyList()))
    private val handling = AtomicReference<StreamHandling>(StreamHandling.NotYet)
    private val running = AtomicInt(0)

    private sealed interface Live {
        class Open(
            val streams: List<LiveStream>,
        ) : Live

        class Closed(
            val end: WebTransportSessionEnd,
        ) : Live
    }

    /** Who handles the peer's streams now. */
    fun handling(): StreamHandling = handling.load()

    /** How many streams of the session have a direction open. */
    val liveCount: Int
        get() =
            when (val now = live.load()) {
                is Live.Open -> now.streams.size
                is Live.Closed -> 0
            }

    /** Tracks [raw] from now on, unless the session ended first. */
    fun adopt(raw: RawStream): StreamAdoption {
        val stream = LiveStream(session, raw)
        while (true) {
            when (val now = live.load()) {
                is Live.Closed -> {
                    stream.abandon(WebTransportWire.WT_SESSION_GONE)
                    return StreamAdoption.SessionEnded(now.end)
                }
                is Live.Open -> if (live.compareAndSet(now, Live.Open(now.streams + stream))) return StreamAdoption.Adopted(stream)
            }
        }
    }

    /** [stream] left both directions: the session no longer tracks it. */
    fun forget(stream: LiveStream) {
        while (true) {
            val now = live.load()
            if (now !is Live.Open) return
            if (live.compareAndSet(now, Live.Open(now.streams.filterNot { it === stream }))) return
        }
    }

    /** The session ended as [end] says: every live stream is reset and stopped with `WT_SESSION_GONE`. */
    fun sessionGone(end: WebTransportSessionEnd) {
        when (val was = live.exchange(Live.Closed(end))) {
            is Live.Open -> was.streams.forEach { it.abandon(WebTransportWire.WT_SESSION_GONE) }
            is Live.Closed -> Unit
        }
    }

    /**
     * Registers [handler] for the streams the peer opens, then waits for the session's end and for every handler run to
     * return. Streams held for a handler go to it at once.
     */
    suspend fun handle(handler: suspend (WebTransportIncomingStream) -> Unit): WebTransportStreamsHandled {
        if (!handling.compareAndSet(StreamHandling.NotYet, StreamHandling.Handling(handler))) {
            return WebTransportStreamsHandled.AlreadyHandled
        }
        session.table.signal()
        val end = session.awaitEnd()
        while (true) {
            val change = session.table.watch()
            if (running.load() == 0) return WebTransportStreamsHandled.Ended(end)
            change.await()
        }
    }

    /**
     * Runs [handler] on the peer's stream [raw], in the caller's coroutine (the stream's routing handler). A handler that
     * throws resets and stops its stream with application code 0, and the session lives on.
     */
    suspend fun runIncoming(
        raw: RawStream,
        wrap: (LiveStream) -> WebTransportIncomingStream,
        handler: suspend (WebTransportIncomingStream) -> Unit,
    ) {
        // Counted before it is adopted: a session whose end was seen with no handler running starts none after.
        running.addAndFetch(1)
        try {
            val stream =
                when (val adopted = adopt(raw)) {
                    is StreamAdoption.SessionEnded -> return
                    is StreamAdoption.Adopted -> adopted.stream
                }
            try {
                handler(wrap(stream))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                stream.abandon(WebTransportWire.toHttp3ErrorCode(0))
            } finally {
                // The core completes the stream once its handler returns.
                stream.left(LiveStream.SEND or LiveStream.RECEIVE)
            }
        } finally {
            if (running.addAndFetch(-1) == 0) session.table.signal()
        }
    }

    /** Opens a bidirectional stream whose first bytes are the `WT_STREAM` signal and the session id (draft-17 §4.3). */
    suspend fun openBidi(): WebTransportStreamOpen<WebTransportStream> {
        when (val now = session.state()) {
            is SessionState.Ended -> return WebTransportStreamOpen.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        val opened = session.table.link.openRawStream()
        return opened.fold(
            { quic ->
                started(RawStream.Both(quic.send, quic.receive), quic.send, WebTransportWire.WT_BIDI_STREAM_SIGNAL) {
                    WebTransportStream(WebTransportSendStream(quic.send, it), WebTransportReceiveStream(quic.receive, it))
                }
            },
            { notOpened(it) },
        )
    }

    /** Opens a unidirectional stream whose first bytes are its type, 0x54, and the session id (draft-17 §4.2). */
    suspend fun openUni(): WebTransportStreamOpen<WebTransportSendStream> {
        when (val now = session.state()) {
            is SessionState.Ended -> return WebTransportStreamOpen.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        val opened = session.table.link.openRawSendStream()
        return opened.fold(
            { quic ->
                started(RawStream.SendOnly(quic), quic, WebTransportWire.WT_UNI_STREAM_TYPE) { WebTransportSendStream(quic, it) }
            },
            { notOpened(it) },
        )
    }

    // Queues the stream's header as its first bytes, so the peer learns of the stream before the application writes;
    // a header QUIC refused ends the direction, and the application's first write answers why.
    private inline fun <S> started(
        raw: RawStream,
        send: QuicSendStream,
        type: Long,
        wrap: (LiveStream) -> S,
    ): WebTransportStreamOpen<S> {
        val id = session.id.id
        val header =
            session.table.link.pool
                .allocate(VarIntCodec.encodedLength(type) + VarIntCodec.encodedLength(id))
        try {
            VarIntCodec.encode(header, type, EncodeContext.Empty)
            VarIntCodec.encode(header, id, EncodeContext.Empty)
            header.resetForRead()
            send.trySend(header)
        } finally {
            header.freeIfNeeded()
        }
        return when (val adopted = adopt(raw)) {
            is StreamAdoption.Adopted -> WebTransportStreamOpen.Opened(wrap(adopted.stream))
            is StreamAdoption.SessionEnded -> WebTransportStreamOpen.SessionEnded(adopted.end)
        }
    }

    private fun notOpened(why: StreamOpen.NotOpened): WebTransportStreamOpen.NotOpened =
        when (why) {
            is StreamOpen.NotOpened.ConnectionEnded ->
                WebTransportStreamOpen.SessionEnded(session.endOr { WebTransportSessionEnd.ConnectionEnded(why.end) })
            StreamOpen.NotOpened.DeadlinePassed -> WebTransportStreamOpen.DeadlinePassed
        }
}
