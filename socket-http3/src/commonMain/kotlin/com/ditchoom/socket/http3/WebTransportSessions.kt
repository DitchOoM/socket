@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.quic.QuicStreamId
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** How many WebTransport sessions a connection carries at once. */
@JvmInline
internal value class WebTransportSessionLimit(
    val sessions: UInt,
) {
    companion object {
        /** draft-17 §5.1: without session flow control a connection carries one session. */
        val WithoutFlowControl: WebTransportSessionLimit = WebTransportSessionLimit(1u)
    }
}

/** What admitting a session answered. */
internal sealed interface SessionAdmit {
    /** [session] is in the table, [SessionState.Pending]. */
    class Admitted(
        val session: WebTransportSessionCore,
    ) : SessionAdmit

    /** The connection already carries as many sessions as its limit; nothing was added. */
    data object OverLimit : SessionAdmit
}

/** What looking a session up by its id answered. */
internal sealed interface SessionLookup {
    /** The live session, [session]. */
    class Found(
        val session: WebTransportSessionCore,
    ) : SessionLookup

    /** No live session has that id: never opened, refused, or ended. */
    data object NotFound : SessionLookup
}

/**
 * The WebTransport sessions of one HTTP/3 connection, by session id (the CONNECT stream's id). Lock-free: the table is
 * an immutable map swapped by compare-and-set, as sessions are few (one under draft-17 without flow control).
 */
internal class WebTransportSessions(
    private val limit: WebTransportSessionLimit,
) {
    private val live = AtomicReference<Map<Long, WebTransportSessionCore>>(emptyMap())

    /** How many sessions are in the table now. */
    val size: Int get() = live.load().size

    /** Adds a [SessionState.Pending] session for the CONNECT stream [id], unless the table is at its limit. */
    fun admit(id: QuicStreamId): SessionAdmit {
        while (true) {
            val now = live.load()
            if (now.size.toUInt() >= limit.sessions) return SessionAdmit.OverLimit
            val session = WebTransportSessionCore(id, this)
            if (live.compareAndSet(now, now + (id.id to session))) return SessionAdmit.Admitted(session)
        }
    }

    /**
     * A server's admission of the CONNECT on [connect]: over the limit, the stream is reset with `H3_REQUEST_REJECTED`
     * (draft-17 §5.1), which tells the client no application saw the request and it may retry elsewhere.
     */
    suspend fun admitConnect(connect: H3Stream): SessionAdmit =
        when (val admitted = admit(connect.streamId)) {
            is SessionAdmit.Admitted -> admitted
            SessionAdmit.OverLimit -> {
                connect.reset(Http3ErrorCode.REQUEST_REJECTED)
                admitted
            }
        }

    /** The live session whose CONNECT stream is [id]. */
    fun find(id: QuicStreamId): SessionLookup =
        when (val session = live.load()[id.id]) {
            null -> SessionLookup.NotFound
            else -> SessionLookup.Found(session)
        }

    /** Takes [session] out of the table; it no longer counts against the limit. */
    internal fun remove(session: WebTransportSessionCore) {
        while (true) {
            val now = live.load()
            if (now[session.id.id] !== session) return
            if (live.compareAndSet(now, now - session.id.id)) return
        }
    }
}
