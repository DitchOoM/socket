package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.DropReason
import com.ditchoom.quic.quiche.core.conn.Collected
import com.ditchoom.quic.quiche.core.conn.LingerView
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.Room
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** Whether a client may start a connection as it came. */
private enum class Claim { Granted, Taken }

/**
 * A server's routing: each datagram, whichever socket it arrived on, goes to the connection its destination id names;
 * an unsupported version is answered with Version Negotiation, an Initial without a token that proves its address
 * with Retry when address validation is on, and otherwise an Initial starts a connection through [admission], unless as many as the server keeps wait in [line]: it is refused. Serves
 * every connection it routes to and removes each one that ended. Every connection owns its peer's address and
 * `recv_info`, built once when it is accepted; no table is keyed by address. Loop thread only.
 */
@LoopOnly
internal class Demux(
    private val admission: Admission,
    private val line: AcceptRoom,
    private val stateless: Stateless,
    private val scratch: DemuxScratch,
    private val port: LoopPort<LoopWork, ConnEnd>,
    private val clock: LoopClock,
    val counts: ServerCounts,
    close: CloseChoice,
) {
    private val header = PacketHeader()

    /** The socket the datagram being routed arrived on, as [header] is its header: its replies leave by that socket. */
    private var arrival = SocketTicket.FIRST
    private val table = RouteTable<ServerPeer>()

    /** The ids clients left for the one a Retry gave them, while their connections live: an Initial that names one is for nobody. */
    private val left = RouteTable<ServerPeer>()
    private val spares = SpareRoutes(table, admission)
    private val peers = ArrayList<ServerPeer>()
    private val ended = EndedIds(ENDED_IDS)
    private val life = ServerLife(close)
    private val tick = PassTick()
    private var mode = DemuxMode.Receiving

    /** The connections routed to: read it on the loop, or once the server is quiet. */
    val connections: Int get() = peers.size

    /** The connection ids kept for living connections, spare and left ids included: read it on the loop, or once the server is quiet. */
    val routes: Int get() = table.size + left.size

    /** Once the server is quiet: where each connection still routed stands, for evidence when one stays. */
    fun routedViews(): List<LingerView> = peers.map { it.conn.lingerView() }

    fun phase(): ServerPhase = life.view()

    /** Whether what is still to be sent at [now] may wait for the socket. */
    fun lastSends(now: Nanos): LastSends = life.lastSends(now)

    /** [datagrams] could not leave before the server's drain bound. */
    fun unsent(datagrams: Int) = counts.unsent(datagrams)

    fun passBegins() {
        admission.passBegins()
    }

    /** Routes every datagram of [batch], read on the socket [on] names; replies without a connection go into [out]. */
    fun route(
        batch: ReceiveBatch,
        out: SendBatch,
        at: Nanos,
        on: SocketTicket,
    ) {
        arrival = on
        for (i in 0 until batch.count) routeOne(batch.bytesAt(i), batch.lengthAt(i), batch.fromAt(i), batch.toAt(i), out, at)
    }

    /** Starts a chunk of the held Initials, oldest first; [Admitted.More] when the loop should read and come back. */
    fun admitSome(out: SendBatch): Admitted {
        admission.chunkBegins()
        mode = DemuxMode.Admitting
        val backlog = admission.backlog
        val at = clock.now()
        while (admission.mayTakeMore()) {
            arrival = backlog.oldestOn()
            when (backlog.oldestStanding()) {
                Standing.Waiting -> routeOne(backlog.oldest(), backlog.oldestLength(), backlog.oldestFrom(), backlog.oldestTo(), out, at)
                Standing.Withdrawn -> {
                    header.read(backlog.oldest(), backlog.oldestLength())
                    counts.unknownDropped()
                }
            }
            admission.settled(header.cid) // The header still reads the oldest Initial.
            backlog.dropOldest()
        }
        mode = DemuxMode.Receiving
        return admission.afterChunk()
    }

    /** The last reading the last [turn] made. */
    private var turnedAt = Nanos(0L)

    /** Where the next [turn] begins: after the connection whose output filled the last one's batch, so each one has its share of a pass. */
    private var first = 0

    fun turnedAt(): Nanos = turnedAt

    /** Serves every connection the loop is inside, removes the ended ones, and steps the shutdown; the loop leaves the rest at [sent]. */
    fun turn(out: SendBatch): Collected {
        val from = first
        if (serve(from, peers.size, out) == Collected.MoreWaiting) return Collected.MoreWaiting
        if (serve(0, minOf(from, peers.size), out) == Collected.MoreWaiting) return Collected.MoreWaiting
        turnedAt = clock.now()
        when (life.step(turnedAt, unsettled())) {
            ServerStep.Serving -> Unit
            ServerStep.Finish -> endAll(ConnEnd.ServerClosed)
            ServerStep.FinishAtBound -> endAtBound()
        }
        if (admission.owesPass()) tick.owe(port)
        return Collected.Everything
    }

    /** Serves the connections at [from] until [until]; those at [until] and after, if any, are served already. [Collected.MoreWaiting] with [out] full. */
    private fun serve(
        from: Int,
        until: Int,
        out: SendBatch,
    ): Collected {
        var i = from
        var end = until
        while (i < end) {
            val peer = peers[i]
            val before = out.pending
            when (peer.conn.turn(out)) {
                Collected.MoreWaiting -> {
                    if (out.room() == Room.Open) continue
                    turnedAt = peer.conn.turnedAt()
                    // One that found no room at all is the next turn's first.
                    first = if (out.pending > before) i + 1 else i
                    return Collected.MoreWaiting
                }
                // A server's one socket carries every connection: what it has no room for holds none of them back.
                Collected.Everything, Collected.Abandoned, Collected.CloseOut, Collected.HeldBack, Collected.Overtaken -> Unit
            }
            if (peer.conn.life() is Life.Ended) {
                unroute(peer)
                // The last of the list took its place: one still to serve, or one served already.
                if (peers.size < end) end = peers.size else i++
            } else {
                spares.retire(peer)
                spares.issue(peer)
                i++
            }
        }
        return Collected.Everything
    }

    /** The batch [turn] wrote into was sent: the loop leaves each connection it served; [Collected.MoreWaiting] when one has work again. */
    fun sent(): Collected {
        var collected = Collected.Everything
        for (i in peers.indices) if (peers[i].conn.sent() == Collected.MoreWaiting) collected = Collected.MoreWaiting
        return collected
    }

    /**
     * Stops taking connections and tells each one to close; the server stops once every close is out, or at the drain
     * bound. A connection the loop may enter is served in the next pass; a caller inside wakes the loop when it leaves.
     */
    fun beginShutdown() {
        if (life.begin(clock.now(), port) != ServerPhase.Running) return
        for (peer in peers) peer.conn.closeForServer()
    }

    /** Starts no new connection from here on; the ones it has go on. */
    fun refuseNew() = life.refuse()

    /** Ends every connection with [end] and lets go of each; the server takes no more. */
    fun endAll(end: ConnEnd) {
        life.stopped(clock.now())
        for (peer in peers) peer.conn.endWithLoop(end)
        while (peers.isNotEmpty()) unroute(peers[peers.size - 1])
    }

    /** How many connections still have a close that is not out; indexed, as an iterator costs a turn 32 B until C2 compiles it. */
    private fun unsettled(): Int {
        var count = 0
        for (i in peers.indices) if (!peers[i].conn.closeSettled()) count++
        return count
    }

    /** The drain bound passed: each connection whose close is not out ends saying so, and is counted. */
    private fun endAtBound() {
        life.stopped(clock.now())
        for (peer in peers) {
            if (peer.conn.closeSettled()) {
                peer.conn.endWithLoop(ConnEnd.ServerClosed)
            } else {
                counts.closeUnsettled()
                peer.conn.endWithLoop(ConnEnd.ServerClosedUnsettled)
            }
        }
        while (peers.isNotEmpty()) unroute(peers[peers.size - 1])
    }

    private fun routeOne(
        datagram: NativeBytes,
        length: Int,
        from: PeerKey,
        to: PeerKey,
        out: SendBatch,
        at: Nanos,
    ) {
        when (header.read(datagram, length)) {
            Wire.Short -> deliver(datagram, length, from, at) { stateless.reset(header, length, from, to, arrival, out, at) }
            // 0-RTT for no connection waits with the held Initial whose id it names ([EarlyHold]): the 0-RTT a client sent
            // with its Initial reaches the connection that Initial starts. Any other long header for no connection is dropped.
            Wire.ZeroRttV1 -> deliver(datagram, length, from, at) { admission.holdEarly(mode, header.cid, datagram, length, from, arrival) }
            Wire.OtherV1 -> deliver(datagram, length, from, at) { counts.unknownDropped() }
            Wire.InitialV1 ->
                when (val route = table.find(header.cid)) {
                    is Route<ServerPeer> -> deliverTo(route.owner, datagram, length, from, at)
                    is RouteLink.End -> routeUnrouted(datagram, length, from, to, out, at)
                }
            Wire.UnsupportedVersion ->
                if (length < MIN_INITIAL) counts.runtDropped() else stateless.negotiate(header, datagram, from, to, arrival, out, at)
            Wire.Unroutable -> counts.unknownDropped()
        }
    }

    /** The Initial read into [header] names no connection: a late one of a client that has or had one, or one that may start one. */
    private fun routeUnrouted(
        datagram: NativeBytes,
        length: Int,
        from: PeerKey,
        to: PeerKey,
        out: SendBatch,
        at: Nanos,
    ) {
        // Not handed to the connection: its Initial keys come from the id the Retry gave (RFC 9001 section 5.2), so it could not read it.
        if (left.find(header.cid) is Route<ServerPeer>) return counts.unknownDropped()
        when (val gone = ended.find(header.cid)) {
            is Route<EndedId> ->
                when (val was = gone.owner) {
                    is EndedId.Stale -> counts.unknownDropped(DropReason.AfterConnectionEnded)
                    is EndedId.HandshakeTimedOut -> start(datagram, length, from, to, out, at, ServerId.Again(gone, was.c0, was.c1))
                }
            is RouteLink.End -> start(datagram, length, from, to, out, at, ServerId.Drawn)
        }
    }

    private inline fun deliver(
        datagram: NativeBytes,
        length: Int,
        from: PeerKey,
        at: Nanos,
        unrouted: () -> Unit,
    ) = when (val route = table.find(header.cid)) {
        is Route<ServerPeer> -> deliverTo(route.owner, datagram, length, from, at)
        is RouteLink.End -> unrouted()
    }

    private fun deliverTo(
        peer: ServerPeer,
        datagram: NativeBytes,
        length: Int,
        from: PeerKey,
        at: Nanos,
    ) {
        counts.routedOne()
        peer.arrivals.arrived(length)
        // Whatever socket it arrived on, it goes to the connection its id names: a socket is a route, not an identity.
        peer.conn.received(datagram, length, from, at, arrival)
    }

    /** An Initial that names no connection: a new one, if the server takes it, whose own id is [id]. */
    private fun start(
        datagram: NativeBytes,
        length: Int,
        from: PeerKey,
        to: PeerKey,
        out: SendBatch,
        at: Nanos,
        id: ServerId,
    ) {
        if (life.view() != ServerPhase.Running) return counts.unknownDropped(DropReason.ServerNotAccepting)
        if (length < MIN_INITIAL) return counts.runtDropped()
        when (line.now()) {
            LineRoom.Free -> Unit
            LineRoom.Full -> return stateless.refuse(header, datagram, from, to, arrival, out, at)
        }
        // One that belongs to a held Initial is that client's, already answered: it is matched before anything is asked of it.
        when (mode) {
            DemuxMode.Receiving ->
                when (admission.join(header.cid, datagram, length, from, to, arrival)) {
                    Joined.Yes -> return
                    Joined.No -> Unit
                }
            DemuxMode.Admitting -> Unit
        }
        when (val tokens = stateless.tokens) {
            is Tokens.None -> admit(Admit.Fresh, id, datagram, length, from, to, at)
            is Tokens.Of ->
                when (
                    val screened =
                        stateless.screen(
                            tokens,
                            header,
                            datagram,
                            length,
                            from,
                            to,
                            arrival,
                            scratch,
                            clock.now(),
                            out,
                            levelOf(mode),
                        )
                ) {
                    is Screened.Start ->
                        when (claim(screened.how, from)) {
                            Claim.Granted -> admit(screened.how, id, datagram, length, from, to, at)
                            Claim.Taken -> counts.unknownDropped()
                        }
                    is Screened.Answered -> Unit
                }
        }
    }

    /**
     * Whether the client at [from] may start a connection [how]. One that comes with a Retry's token has left the id it chose:
     * a client that heard anything from a connection under that id ignores the Retry (RFC 9000 section 17.2.5.2), so what copies
     * of its first Initial started, or would start, is given up. The id is not granted while it is another client's, one whose
     * handshake completed, or one that was left for another Retry already: a client takes one Retry for one attempt.
     */
    private fun claim(
        how: Admit,
        from: PeerKey,
    ): Claim {
        when (how) {
            is Admit.Fresh, is Admit.Proven -> return Claim.Granted
            is Admit.Redeemed -> {
                if (left.find(how.original) is Route<ServerPeer>) return Claim.Taken
                when (val route = table.find(how.original)) {
                    is Route<ServerPeer> -> {
                        val peer = route.owner
                        if (peer.from != from || peer.handshake.completed()) return Claim.Taken
                        counts.leftForRetry()
                        peer.conn.endWithLoop(ConnEnd.Released)
                        unroute(peer)
                    }
                    is RouteLink.End -> Unit
                }
                admission.backlog.withdraw(how.original, from)
                return Claim.Granted
            }
        }
    }

    /**
     * An Initial read from the socket is judged by how busy the server is now; one replayed from the backlog was judged when
     * it was held (a Retry is owed then, not when its turn comes), so it is not asked again: only its token is read.
     */
    private fun levelOf(mode: DemuxMode): Busyness.Level =
        when (mode) {
            DemuxMode.Receiving -> admission.busyLevel()
            DemuxMode.Admitting -> Busyness.Level.Calm
        }

    private fun admit(
        how: Admit,
        id: ServerId,
        datagram: NativeBytes,
        length: Int,
        from: PeerKey,
        to: PeerKey,
        at: Nanos,
    ) {
        when (mode) {
            DemuxMode.Receiving -> return admission.hold(header.cid, datagram, length, from, to, arrival)
            DemuxMode.Admitting -> Unit
        }
        if (admission.sharesApply() && holds(from) >= admission.shareLimit) return counts.shareRefused(from)
        val accepted =
            when (val accepted = admission.accept(how, id, datagram, header, from, to, arrival, scratch)) {
                is Accepted.Peer -> accepted
                is Accepted.Refused -> return
            }
        when (id) {
            is ServerId.Again -> ended.forget(id.ended)
            is ServerId.Drawn -> Unit
        }
        val peer = accepted.peer
        stateless.accepted(accepted.handle, how, from, scratch, clock.now())
        val own = table.add(admission.newCid, peer)
        peer.routed(
            when (how) {
                is Admit.Fresh, is Admit.Proven -> FirstRoutes.Chosen(own, table.add(header.cid, peer))
                is Admit.Redeemed -> {
                    when (val before = ended.find(how.original)) {
                        is Route<EndedId> -> ended.forget(before)
                        is RouteLink.End -> Unit
                    }
                    FirstRoutes.Retried(own, left.add(how.original, peer))
                }
            },
        )
        peers.list(peer)
        peer.conn.received(datagram, length, from, at, arrival)
        val early = admission.early
        while (early.take(header.cid) == EarlyHeld.Yes) {
            arrival = early.takenOn()
            deliverTo(peer, early.taken(), early.takenLength(), early.takenFrom(), at)
        }
    }

    /** Handshakes begun and not finished, as the bound counts them: for tests and facts. */
    fun handshakesInProgress(): Long = admission.handshakesInProgress()

    /** Unfinished handshakes [from]'s address holds. */
    fun holdsFrom(from: PeerKey): Int = holds(from)

    /**
     * The unfinished handshakes the address [from] holds: an IPv4 address, an IPv6 /64. Established connections are not
     * counted. Read only while busy, once per Initial that would start a connection.
     */
    private fun holds(from: PeerKey): Int {
        var count = 0
        for (i in peers.indices) {
            val peer = peers[i]
            if (!peer.handshake.completed() && sameAddress(peer.from, from)) count++
        }
        return count
    }

    private fun sameAddress(
        a: PeerKey,
        b: PeerKey,
    ): Boolean = a.family == b.family && a.hi == b.hi && (a.family == PeerFamily.V6 || a.lo == b.lo)

    /** [peer] ended: its routes go, and its memory is released once nobody is inside it. */
    private fun unroute(peer: ServerPeer) {
        when (val routes = peer.routes) {
            is FirstRoutes.None -> Unit
            is FirstRoutes.Chosen -> {
                table.remove(routes.own)
                table.remove(routes.chose)
                ended.remember(routes.chose, endedAs(peer, routes.own))
            }
            is FirstRoutes.Retried -> {
                table.remove(routes.own)
                left.remove(routes.left)
                ended.remember(routes.own, endedAs(peer, routes.own))
                ended.remember(routes.left, EndedId.Stale)
            }
        }
        peer.spareRoutes { table.remove(it) }
        peers.unlist(peer)
        peer.conn.release(peer.freed)
    }

    /**
     * What the id [peer]'s client sent its Initials to routes to once it ended: the connection again, under its [own] id, when
     * quiche timed it out before its handshake completed; nothing otherwise.
     */
    private fun endedAs(
        peer: ServerPeer,
        own: Route<ServerPeer>,
    ): EndedId {
        val life = peer.conn.life()
        if (life !is Life.Ended || peer.handshake.completed()) return EndedId.Stale
        return if (life.end is ConnEnd.IdleTimeout) EndedId.HandshakeTimedOut(own.c0, own.c1) else EndedId.Stale
    }

    private companion object {
        /** RFC 9000 section 14.1: a client's first datagram is at least this large. */
        const val MIN_INITIAL = 1200

        /** First destination ids a stale Initial still finds: those of as many ended connections as the default backlog holds, two each. */
        const val ENDED_IDS = 2 * AdmissionBounds.DEFAULT_BACKLOG
    }
}
