package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.LoopOnly

/** What an ended connection's first destination id routes to. */
internal sealed interface EndedId {
    /**
     * The connection completed its handshake, or was closed, or its client left this id for the one a Retry gave it: a late
     * Initial that names it is stale and starts nothing.
     */
    data object Stale : EndedId

    /**
     * The connection timed out before its handshake completed. Its client, which still sends Initials to its first
     * destination id, never heard the server (RFC 9000 section 7.2: a client that hears the server's first Initial sends to
     * the server's id from then on) and is still trying on its own backoff, which can outlast the server's idle timeout.
     * Its Initial starts the connection again, under the id the server picked before ([c0], [c1]).
     */
    class HandshakeTimedOut(
        val c0: Long,
        val c1: Long,
    ) : EndedId
}

/**
 * The first destination ids of connections that ended lately. A client's Initial read after its connection ended (a
 * retransmit sent before the server answered, read late) is stale: it finds the id here and starts no connection; one
 * whose connection's handshake timed out unanswered starts it again ([EndedId.HandshakeTimedOut]). A connection that came
 * by a Retry has two: the id the Retry gave its client, and the one the client left for it. A client picks a fresh
 * random id for each connection it makes (RFC 9000 section 7.2), so no new one is refused. The oldest is forgotten once
 * [capacity] are kept.
 */
@LoopOnly
internal class EndedIds(
    private val capacity: Int,
) {
    private val table = RouteTable<EndedId>()
    private val order = ArrayList<Route<EndedId>>(0)
    private var oldest = 0

    /** [route] was a first destination id of a connection that ended now, as [ended] says. */
    fun remember(
        route: Route<*>,
        ended: EndedId,
    ) {
        val kept = table.insert(route.retargeted(ended))
        if (order.size < capacity) {
            order.add(kept)
        } else {
            table.remove(order[oldest])
            order[oldest] = kept
            oldest = (oldest + 1) % capacity
        }
    }

    /** The ended connection's id [cid] names, or [RouteLink.End]. */
    fun find(cid: CidRead): RouteLink<EndedId> = table.find(cid)

    /** [route]'s id is a living connection's again. Its place in the order is left to age out. */
    fun forget(route: Route<EndedId>) = table.remove(route)
}
