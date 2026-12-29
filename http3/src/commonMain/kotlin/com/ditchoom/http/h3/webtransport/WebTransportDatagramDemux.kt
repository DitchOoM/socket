package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.HttpDatagramRoute
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.io.datagram.DatagramReceipt

/** Why the connection's datagram demux stopped. */
internal sealed interface DatagramDemuxEnd {
    /** No datagram will arrive, as [why] says. */
    class Stopped(
        val why: DatagramReceipt.Closed,
    ) : DatagramDemuxEnd

    /** A datagram broke RFC 9297's framing: the HTTP/3 connection closes with [violation]'s code. */
    class Violated(
        val violation: DatagramViolation,
    ) : DatagramDemuxEnd
}

/**
 * The sessions' share of a connection's HTTP datagrams: [register] gives a session its [SessionDatagrams] and
 * a route among the connection's ([com.ditchoom.http.h3.HttpDatagramRoutes]), which it leaves when it ends. A session that ended (its id
 * stays valid, draft-17 §4) or that was never registered is a drop, counted in [unrouted], never an error.
 */
internal class WebTransportDatagramDemux(
    link: QuicLink,
    /** Makes the sessions' slot rings. */
    private val factory: BufferFactory,
) {
    private val routes = link.datagramRoutes

    /** How many sessions are registered to receive. */
    internal val registered: Int get() = routes.size

    /** Datagrams dropped here: for a session that is unknown, ended, or cannot take one yet. */
    val unrouted: Long get() = routes.unrouted

    /** [core]'s datagrams, queued up to [bound] and read with `receive`. */
    fun register(
        core: WebTransportSessionCore,
        carried: LinkDatagrams.Negotiated,
        bound: DatagramQueueBound = DatagramQueueBound.Default,
    ): SessionDatagrams {
        val session = SessionDatagrams(core, carried, factory, bound)
        val route = HttpDatagramRoute(session.sessionId) { session.deliver(it) }
        routes.add(route)
        // Registered before the handler: a session that ended already runs it at once and removes what was just added.
        val leave = {
            session.ended()
            routes.remove(route)
        }
        core.ended.invokeOnCompletion { leave() }
        // A session whose CONNECT was refused never ends, so it leaves here.
        core.refused.invokeOnCompletion { leave() }
        return session
    }

    /** Reads and routes the connection's datagrams until none will arrive, or one is malformed. */
    suspend fun run(): DatagramDemuxEnd = routes.run()
}
