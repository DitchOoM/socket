@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.tell
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.neverIntercepted
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamOpen
import com.ditchoom.quic.QuicStreamId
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

        /** [unread]: the streams whose receiving direction was open at the end, which keep what QUIC holds until read or [sweep]. */
        class Closed(
            val end: WebTransportSessionEnd,
            val unread: List<LiveStream>,
        ) : Live
    }

    /** Who handles the peer's streams now. */
    fun handling(): StreamHandling = handling.load()

    /** The ids of the streams of the session that have a direction open now. */
    fun liveIds(): List<QuicStreamId> =
        when (val now = live.load()) {
            is Live.Open -> now.streams.map { it.id }
            is Live.Closed -> emptyList()
        }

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

    /**
     * The session ended as [end] says: every live stream is reset and stopped with `WT_SESSION_GONE`. Answers how many streams
     * it found open, and how many of those with a receiving direction open; none when an end was seen before.
     */
    fun sessionGone(end: WebTransportSessionEnd): StreamsAtEnd {
        while (true) {
            when (val was = live.load()) {
                is Live.Open -> {
                    val receiving = was.streams.filter { it.isOpen(LiveStream.RECEIVE) }
                    if (!live.compareAndSet(was, Live.Closed(end, receiving))) continue
                    was.streams.forEach { it.sessionEnded(WebTransportWire.WT_SESSION_GONE) }
                    return StreamsAtEnd(was.streams.size, receiving.size, was.streams.map { it.id })
                }
                is Live.Closed -> return StreamsAtEnd(0, 0, emptyList())
            }
        }
    }

    /** What a session's end found among its streams: [streams] open, [receiving] of them with the receiving direction open. */
    class StreamsAtEnd(
        val streams: Int,
        val receiving: Int,
        /** The ids of the [streams] found open. */
        val ids: List<QuicStreamId>,
    )

    /**
     * The app is done with the session (its block returned): the streams that kept what QUIC held for them, for a read that
     * never came, are stopped with `WT_SESSION_GONE`, so their memory and their share of the connection's flow-control window go back.
     */
    fun sweep() {
        val now = live.load()
        if (now !is Live.Closed) return
        val stopped = now.unread.filter { it.stopUnread(WebTransportWire.WT_SESSION_GONE) }
        if (stopped.isNotEmpty()) session.tell { StreamsLeftUnread(it, stopped.size, stopped.map { stream -> stream.id }) }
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
     * throws is a bug in the app: its stream is reset and stopped with `H3_INTERNAL_ERROR`, and the session ends with
     * [WebTransportAbort.HandlerFailed] holding what it threw (the session's block learns it from its end).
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
            } catch (thrown: Throwable) {
                stream.abandon(Http3ErrorCode.INTERNAL_ERROR)
                session.settle(WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.HandlerFailed(thrown)))
            } finally {
                // The core completes the stream once its handler returns.
                stream.left(LiveStream.SEND or LiveStream.RECEIVE)
            }
        } finally {
            if (running.addAndFetch(-1) == 0) session.table.signal()
        }
    }

    /** Opens a bidirectional stream whose first send carries the `WT_STREAM` signal and the session id (draft-17 §4.3). */
    suspend fun openBidi(wait: Deadline = Deadline.UntilClosed): WebTransportStreamOpen<WebTransportStream> {
        when (val now = session.state()) {
            is SessionState.Ended -> return WebTransportStreamOpen.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        return when (val opened = session.table.link.openRawStream(wait)) {
            is StreamOpen.Opened -> {
                val quic = opened.stream
                started(RawStream.Both(quic.send, quic.receive)) {
                    WebTransportStream(
                        WebTransportSendStream(quic.send.seam, it, owed(WebTransportWire.WT_BIDI_STREAM_SIGNAL)),
                        WebTransportReceiveStream(quic.receive.seam, it),
                    )
                }
            }
            is StreamOpen.NotOpened -> notOpened(opened)
        }
    }

    /** Opens a unidirectional stream whose first send carries its type, 0x54, and the session id (draft-17 §4.2). */
    suspend fun openUni(wait: Deadline = Deadline.UntilClosed): WebTransportStreamOpen<WebTransportSendStream> {
        when (val now = session.state()) {
            is SessionState.Ended -> return WebTransportStreamOpen.SessionEnded(now.end)
            SessionState.Pending, SessionState.NotEstablished, SessionState.Open, is SessionState.Draining -> Unit
        }
        return when (val opened = session.table.link.openRawSendStream(wait)) {
            is StreamOpen.Opened -> {
                val quic = opened.stream
                started(RawStream.SendOnly(quic)) { WebTransportSendStream(quic.seam, it, owed(WebTransportWire.WT_UNI_STREAM_TYPE)) }
            }
            is StreamOpen.NotOpened -> notOpened(opened)
        }
    }

    private fun owed(type: Long): HeaderDue.Owed = HeaderDue.Owed(type, session.id.id)

    // Nothing is sent at the open: the stream's header goes in front of its first value, so the peer learns of the stream
    // with the first bytes the application sends.
    private inline fun <S> started(
        raw: RawStream,
        wrap: (LiveStream) -> S,
    ): WebTransportStreamOpen<S> =
        when (val adopted = adopt(raw)) {
            is StreamAdoption.Adopted -> WebTransportStreamOpen.Opened(wrap(adopted.stream))
            is StreamAdoption.SessionEnded -> WebTransportStreamOpen.SessionEnded(adopted.end)
        }

    private suspend fun notOpened(why: StreamOpen.NotOpened): WebTransportStreamOpen.NotOpened =
        when (why) {
            is StreamOpen.NotOpened.ConnectionEnded -> {
                val ended = session.table.link.awaitEnd()
                WebTransportStreamOpen.SessionEnded(session.endOr { WebTransportSessionEnd.ConnectionEnded(ended) })
            }
            StreamOpen.NotOpened.DeadlinePassed -> WebTransportStreamOpen.DeadlinePassed
            is StreamOpen.NotOpened.Intercepted -> neverIntercepted()
        }
}
