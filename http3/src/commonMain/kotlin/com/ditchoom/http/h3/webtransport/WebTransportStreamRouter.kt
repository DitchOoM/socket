@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.abandonIfStalled
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.tell
import com.ditchoom.io.within
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.WaitEnd
import com.ditchoom.sansio.Where
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/** Whether a connection routes WebTransport streams, and to which sessions. */
internal sealed interface WebTransportRouting {
    /** It does not: a 0x54 stream is drained as any unknown type, a client bidi stream is a request. */
    data object Off : WebTransportRouting

    /** Streams naming a session go to it through [endpoint]'s router. */
    class On(
        val endpoint: WebTransportEndpoint,
    ) : WebTransportRouting {
        val router: WebTransportStreamRouter get() = endpoint.router
    }
}

/** What routing one WebTransport stream came to. */
internal sealed interface StreamRouted {
    /** The stream went to its session's handler, which returned, or it was held or refused as the draft says. */
    data object Done : StreamRouted

    /** The stream broke a connection-wide rule: the HTTP/3 connection closes with [error]. */
    class ConnectionError(
        val error: Http3StreamException,
    ) : StreamRouted
}

/**
 * How many streams of one connection may wait for their session at once (draft-17 §4.6: an endpoint MUST limit them).
 * Counted per connection, not per session: a stream for an id no CONNECT has named yet has no session to be counted
 * against, and those are the ones a peer could open without end.
 */
internal class WebTransportStreamHolds(
    private val limit: UInt,
) {
    private val held = AtomicInt(0)

    /** How many streams wait now. */
    val count: Int get() = held.load()

    /** Takes a place for one more waiting stream, unless [limit] wait already. */
    fun take(): HoldTake {
        while (true) {
            val now = held.load()
            if (now.toUInt() >= limit) return HoldTake.Full
            if (held.compareAndSet(now, now + 1)) return HoldTake.Taken
        }
    }

    /** Gives back a place [take] took. */
    fun release() {
        held.addAndFetch(-1)
    }

    companion object {
        /** The default bound: 16 streams, the size of the design's `WebTransportLimits.heldStreams`. */
        val Default: WebTransportStreamHolds get() = WebTransportStreamHolds(16u)
    }
}

/** What [WebTransportStreamHolds.take] answered. */
internal enum class HoldTake { Taken, Full }

/** Where a stream for a session goes, as of one look at the table. */
private sealed interface Route {
    /** Where the stream goes, decided. */
    sealed interface Settled : Route

    /** To [session]'s [handler]. */
    class Deliver(
        val session: WebTransportSessionCore,
        val handler: suspend (WebTransportIncomingStream) -> Unit,
    ) : Settled

    /** Back to the peer, reset and stopped with [code]. */
    class Reject(
        val code: Long,
        val why: ResetWhy,
    ) : Settled

    /** Nowhere yet: its session is not known, not answered, or not handling streams. */
    data object Wait : Route
}

/**
 * Takes a WebTransport stream from HTTP/3's routers once its first varint (0x54, or 0x41 on a bidirectional stream) is
 * read: reads the session id under the head deadline, then gives the stream to its session's handler, holds it, or
 * resets it (draft-17 §4, §4.6, §6). Holding is waiting, not queueing: the stream's own routing handler suspends until
 * the table changes, its place among the connection's [holds] taken, for at most [config]'s read deadline.
 */
internal class WebTransportStreamRouter(
    private val table: WebTransportSessions,
    private val holds: WebTransportStreamHolds,
    private val config: TransportConfig,
) {
    /**
     * Routes [stream], whose type or signal [frames] has read; returns once the session's handler has, or the stream was
     * refused. The rest of its header is waited for [until] the end of the wait of [headWait] that its first byte was waited for with.
     */
    suspend fun route(
        stream: H3Stream,
        frames: Http3StreamReader,
        headWait: Duration,
        until: WaitEnd,
    ): StreamRouted {
        val id =
            try {
                stream.naming({ headWait }) { frames.nextVarInt(until) }
            } catch (stalled: Http3TransportException) {
                // A peer that opens a stream and stops inside its header is abandoned by name (RFC 9114 §4.1.1).
                abandonIfStalled(stream, headWait, stalled)
                return StreamRouted.Done
            } catch (_: Http3StreamException) {
                // The peer ended or reset the stream inside its header: our half goes too.
                stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.HeaderIncomplete)
                return StreamRouted.Done
            }
        // draft-17 §4: a session id is a client-initiated bidirectional stream id; ids of closed sessions are valid.
        if (id and 0x3L !=
            0L
        ) {
            return StreamRouted.ConnectionError(Http3StreamException(Http3Violation.WebTransportH3.WebTransportSessionIdInvalid(id)))
        }
        when (val route = routeOf(QuicStreamId(id))) {
            is Route.Settled -> settle(stream, route)
            Route.Wait -> held(stream, QuicStreamId(id))
        }
        return StreamRouted.Done
    }

    private suspend fun held(
        stream: H3Stream,
        id: QuicStreamId,
    ) {
        when (holds.take()) {
            HoldTake.Full -> return stream.resetQuietly(WebTransportWire.WT_BUFFERED_STREAM_REJECTED, ResetWhy.HoldsFull)
            HoldTake.Taken -> Unit
        }
        table.link.watch.tell {
            StreamHeld(
                Where.Stream(it, stream.streamId.id),
                WebTransportSessionId(id),
                PROTOCOL_WAIT,
            )
        }
        val route =
            try {
                coroutineScope {
                    val connectionEnd = async { table.link.awaitEnd() }
                    try {
                        config.clock.within(PROTOCOL_WAIT, { REJECTED_BUFFERED }) { settled(id, connectionEnd) }
                    } finally {
                        connectionEnd.cancel()
                    }
                }
            } finally {
                holds.release()
            }
        settle(stream, route)
    }

    // Looks again at every change until the stream has a place, or the connection ends.
    private suspend fun settled(
        id: QuicStreamId,
        connectionEnd: Deferred<QuicConnectionEnd>,
    ): Route.Settled {
        while (true) {
            val change = table.watch()
            when (val route = routeOf(id)) {
                is Route.Settled -> return route
                Route.Wait -> Unit
            }
            val woke =
                select {
                    change.onAwait { Woke.Changed }
                    connectionEnd.onAwait { Woke.ConnectionEnded }
                }
            when (woke) {
                Woke.Changed -> Unit
                // A held stream's session can no longer come: nothing waits once the connection is over.
                Woke.ConnectionEnded -> return REJECTED_BUFFERED
            }
        }
    }

    private suspend fun settle(
        stream: H3Stream,
        route: Route.Settled,
    ) {
        when (route) {
            is Route.Deliver -> deliver(stream, route)
            is Route.Reject -> stream.resetQuietly(route.code, route.why)
        }
    }

    private fun routeOf(id: QuicStreamId): Route =
        when (val found = table.find(id)) {
            SessionLookup.NotFound -> Route.Wait
            is SessionLookup.Gone ->
                when (found.left) {
                    SessionLeft.NeverEstablished -> REJECTED_BUFFERED
                    SessionLeft.Ended -> Route.Reject(WebTransportWire.WT_SESSION_GONE, ResetWhy.SessionGone)
                }
            is SessionLookup.Found ->
                when (found.session.state()) {
                    SessionState.Pending -> Route.Wait
                    SessionState.NotEstablished -> REJECTED_BUFFERED
                    is SessionState.Ended -> Route.Reject(WebTransportWire.WT_SESSION_GONE, ResetWhy.SessionGone)
                    SessionState.Open, is SessionState.Draining ->
                        when (val handling = found.session.streams.handling()) {
                            StreamHandling.NotYet -> Route.Wait
                            is StreamHandling.Handling -> Route.Deliver(found.session, handling.handler)
                        }
                }
        }

    private suspend fun deliver(
        stream: H3Stream,
        route: Route.Deliver,
    ) {
        val raw =
            when (val handed = stream.handOver()) {
                is StreamHandOver.Handed -> handed.stream
                StreamHandOver.AlreadyHandedOver -> return
            }
        val streams = route.session.streams
        when (raw) {
            is RawStream.Both ->
                streams.runIncoming(raw, {
                    WebTransportStream(
                        WebTransportSendStream(raw.send.seam, it, HeaderDue.Clear),
                        WebTransportReceiveStream(raw.receive.seam, it),
                    )
                }, route.handler)
            is RawStream.ReceiveOnly -> streams.runIncoming(raw, { WebTransportReceiveStream(raw.receive.seam, it) }, route.handler)
            // A stream the peer opened always has a receiving direction (H3Stream.incoming makes no other).
            is RawStream.SendOnly -> Unit
        }
    }

    private enum class Woke { Changed, ConnectionEnded }

    private companion object {
        /** `WT_BUFFERED_STREAM_REJECTED` (draft-17 §4.6): the stream was not held, or not for long enough. */
        val REJECTED_BUFFERED = Route.Reject(WebTransportWire.WT_BUFFERED_STREAM_REJECTED, ResetWhy.SessionNotEstablished)
    }
}
