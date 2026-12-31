package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.pool.Hold
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicConnectionIdentity
import com.ditchoom.quic.QuicMultipath
import com.ditchoom.quic.ownMigration
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.ConnAddress
import com.ditchoom.quic.quiche.core.conn.ConnMemory
import com.ditchoom.quic.quiche.core.conn.ConnSide
import com.ditchoom.quic.quiche.core.conn.MoveAsk
import com.ditchoom.quic.quiche.core.conn.PathWork
import com.ditchoom.quic.quiche.core.conn.SlotRules
import com.ditchoom.quic.quiche.core.conn.TicketSeen
import com.ditchoom.quic.quiche.core.conn.UnpinnedWork
import com.ditchoom.quic.quiche.core.conn.buildConn
import com.ditchoom.quic.quiche.core.conn.earlyPlanOf
import com.ditchoom.quic.quiche.core.conn.nameQlog
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.loop.Endpoint
import com.ditchoom.quic.quiche.core.loop.ReceiveRest
import com.ditchoom.quic.quiche.core.loop.Route
import com.ditchoom.quic.quiche.core.loop.SharedBatch
import com.ditchoom.quic.quiche.core.loop.SocketDiedNotice
import com.ditchoom.quic.quiche.core.loop.SocketOwnership
import com.ditchoom.quic.quiche.core.loop.Telling
import com.ditchoom.quic.quiche.core.loop.closeBeside
import com.ditchoom.quic.quiche.core.loop.keepBeside
import com.ditchoom.quic.quiche.core.loop.move
import com.ditchoom.quic.quiche.core.loop.promote
import com.ditchoom.quic.quiche.core.loop.rehome
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.ConnFacts
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.path.PathEvent
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.path.SilenceRule
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.path.WantCause
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.Entrant
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.sched.HandlerHome
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.RouteLeads
import com.ditchoom.transport.network.Spread
import com.ditchoom.udp.EncodedSockAddr
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel

/**
 * One client connection's parts on its loop: its socket, the connection, the endpoint that carries it, and the release
 * that frees everything once the endpoint left the loop and nobody is inside. Its output goes through the loop's batch
 * and lanes, which the loop's connections share.
 */
internal class ClientParts(
    private val w: ClientWiring,
    private val peerSockAddr: EncodedSockAddr,
    private val localSockAddr: EncodedSockAddr,
) {
    init {
        // The loop's shared memory is held until this connection's memory is freed.
        when (val held = w.running.hold.acquire()) {
            is Hold.Held -> w.memory.releasing(held.claim)
            is Hold.AlreadyFreed -> raise(Raised.LoopsClosed(held.why), QuicCloseCircumstance.HandshakeFailed)
        }
    }

    private val ownership = w.socket.ownership()

    // Only the loop sends on a lent channel: its io takes one sender at a time.
    private val lanes =
        when (ownership) {
            is SocketOwnership.Owned -> w.running.lanes
            is SocketOwnership.Lent -> CallerLanes.None
        }
    private val socketIo =
        w.socket.ioOf(
            w.ledgers.links,
            w.running.loop.port::poke,
        )
    private val io = w.wrapIo(socketIo.io)
    private val loop = w.running.loop
    private val onLoss = onSocketLossOf(ownership, w.options.migration)
    private val socket =
        SendPort(io, loop.port, lanes, SocketDiedNotice(), loop.counts, loop.callerCounts, hurry = w.hurry, onLoss = onLoss)
    private val alpn = w.memory.native(MAX_ALPN)
    val capture: TraceCapture = w.capture

    /** The server's certificates the handshake copies for the connect's check. */
    val chain = KeptChain()

    /** Whether the connect checks the server's chain after the handshake, and so copies it. */
    private val chainSource = chainSourceOf(w.options, w.memory.factory())

    /** What the connection's silence watch says of its path, and which socket carries it: both wake its network feed. */
    val news = PathNewsCell()

    /** Which socket carries the connection, as the loop publishes it; the connect's socket until the loop says otherwise. */
    val carried = CarriedCell(news.wake, Carried(SocketTicket.FIRST, w.socket.local(), w.openedOn.networkOrNone(), w.pin))

    private val beside = VpnBeside()
    private val edge =
        EdgeState(
            alpn.owner,
            capture,
            w.tickets,
            ChainHome.Kept(chain),
            w.sight,
            ticketWait = ticketWaitOf(chainSource),
            watch = EdgeWatch(w.clocks.marks, beside),
            answers = PeerAnswers.of(w.silence, carried, w.clocks.marks),
            own = w.options.ownMigration(),
        )

    val spread: Spread = w.spread

    /** Whether the connection may go around a VPN. */
    val around: AroundVpn = w.around

    /** When it moves into a VPN that came up beside it. */
    val into: IntoVpn = w.into

    /** How [network], which the connection is on, stands for it now: whoever watches it, and whoever would begin something new on it, hears of a VPN beside it. */
    fun stands(
        network: ConnectionNetwork,
        now: NetworkStands,
    ) {
        beside.stands(network, now)
        edge.watch.tellOfVpn()
    }

    /** As [stands], of the network [on] while the platform's route leads [leads]. */
    fun standsOn(
        on: NetworkId,
        leads: RouteLeads,
    ) {
        when (val may = w.routes) {
            is SocketRoutes.OfTheSystem -> Unit
            is SocketRoutes.Of -> stands(may.allowed.named(on), may.allowed.standsOver(on, leads))
        }
    }

    /**
     * The standby link the caller last asked the connection to keep, which its network feed takes up; shut where none
     * can be held ([standbyDoorOf]).
     */
    val standby: StandbyDoor = standbyDoorOf(w, ownership, news.wake)

    /** What the connection asks of its sockets, each loop work on [endpoint]. */
    private val ask: (SocketAsk) -> Unit = { asked ->
        when (asked) {
            is SocketAsk.OpenBeside ->
                loop.move(endpoint, asked.ticket, asked.wanted.bind, asked.wanted.prior, asked.wanted.network, asked.wanted.pin)
            is SocketAsk.Promote -> loop.promote(endpoint, asked.ticket, asked.left)
            is SocketAsk.KeepBeside -> loop.keepBeside(endpoint, asked.ticket)
            is SocketAsk.CloseBeside -> loop.closeBeside(endpoint, asked.ticket)
        }
    }
    val conn: Conn =
        buildConn(
            rules =
                SlotRules.forWaits(
                    w.running.waits,
                    w.handshake,
                    closeChoiceOf(w.options),
                    datagramRuleOf(w.options),
                    keepAliveRuleOf(w.options),
                    mismatch = w.mismatch,
                    idle = w.options.idleTimeout,
                ),
            q = QuicheConnRef(w.api, w.handle),
            side =
                ConnSide.Client(
                    w.ids,
                    w.offer,
                    w.running.sessions,
                    w.kept,
                    w.tokens,
                    ask,
                    w.access,
                    chainSource,
                    SilenceRule(w.silence, probeCapOf(w.options), news, w.spread, w.pin),
                    earlyPlanOf(
                        QuicheConnRef(w.api, w.handle),
                        w.offer,
                        w.options.resumption,
                        w.tickets.wonUnder(),
                        nativeOf(w.memory.factory()),
                    ),
                    serverCheckedBy(w.options, chainSource),
                    w.refused,
                    ticket = if (w.tickets is ClientTicketHome.Disabled) TicketSeen.Taken else TicketSeen.NotYet,
                ),
            address =
                ConnAddress(
                    SockAddr(peerSockAddr.address, peerSockAddr.length),
                    SockAddr(localSockAddr.address, localSockAddr.length),
                    w.peer,
                    w.socket.local(),
                    SendTarget.ConnectedPeer,
                    SocketTicket.FIRST,
                ),
            memory = ConnMemory(w.running.shared, w.memory.factory(), alpn),
            flight = w.flight,
            capture = capture,
            qlog = w.api.nameQlog(w.handle, capture, QuicRole.Client, w.session, w.clocks.wall),
            port = loop.port,
            socket = socket,
            clock = w.clock,
            time = loop.time,
            sink = edge,
            loopEntrant = Entrant.loopTurn(loop.id, 1),
            counts = ConnCounts(ConnFacts.of(w.observe, w.link, w.running.shared.passes)),
            ledger = w.ledgers.conns,
        )

    /** Runs on the loop once the endpoint left it: frees the connection when nobody is inside, then its memory. */
    private val released =
        Runnable {
            conn.release(
                Runnable {
                    peerSockAddr.free()
                    localSockAddr.free()
                    w.memory.freeAll()
                    w.scope.cancel()
                },
            )
        }

    fun connection(
        factory: BufferFactory,
        remote: SocketAddress,
        identity: QuicConnectionIdentity,
    ): CoreConnection =
        CoreConnection(
            conn,
            edge,
            factory,
            remote,
            identity,
            w.readPolicy,
            w.writePolicy,
            w.scope,
            HandlerSeat(
                when (w.handlers) {
                    HandlerChoice.Auto -> HandlerHome.Auto(w.running.handlers.pool(::poolContained))
                    HandlerChoice.Workers -> HandlerHome.Workers(w.running.handlers.pool(::poolContained))
                    HandlerChoice.ConnectionLoop -> HandlerHome.ConnectionLoop(loop.handlers.pool(::poolContained))
                },
                loop.handlers,
                identity.session,
            ),
            w.options.abortCodes,
            w.socket.hold(),
            standby,
            w.maxFrameBytes,
            w.clocks,
            w.ledgers,
        )

    private val route = Route.Fixed(conn, SharedBatch(w.running.out), carried, ReceiveRest(loop.port) { _, _ -> }, onLoss)
    private val endpoint = Endpoint(socketIo.refs, io, socket, route, released, w.readiness, ownership)

    /** Tests: the endpoint on the loop that carries this connection's sockets. */
    internal val loopEndpoint: Endpoint get() = endpoint

    /** The endpoint joins its loop and the connection's first flight goes out in the loop's next pass. */
    fun start() {
        loop.place(endpoint)
        conn.start()
    }

    /**
     * The setup's thread, only if [start] never ran: closes the socket, gives back the loop's seat and releases the
     * connection here, which hands an unsent ticket back and frees quiche's connection, the sockaddrs, the scope and
     * the memory.
     */
    fun releaseUnstarted() {
        io.close()
        loop.seatGivenBack()
        released.run()
    }

    /**
     * Any thread, after [start]: the address of the socket [ticket] names is on [network] now, so the loop reopens it
     * there if it still carries and was on another network.
     */
    fun rehome(
        ticket: SocketTicket,
        network: NetworkId,
        telling: Telling = Telling.Connection,
    ) = loop.rehome(endpoint, ticket, network, telling)

    /**
     * Any thread, after [start]: the platform's network is the one the socket [ticket] names is on, and the route to the peer leaves from
     * [bind]'s address, that socket's own: the connection stays there, and gives up a move it was asked to make elsewhere.
     */
    fun stays(
        ticket: SocketTicket,
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
        named: NetworkId,
    ) = conn.submit(PathWork(PathEvent.RouteHome(ticket, MoveWanted(bind, prior, network, named))))

    /**
     * Any thread, after [start]: the socket's address is on [network], another network than the socket was opened on, so
     * the connection asks for a socket on a port of its own at [bind]'s address on that network, and moves to it once its
     * path is validated. A connection on a lent socket or a pinned one is never asked; the socket it has carries until the
     * new one does, and carries on if no new one can be opened.
     */
    fun reopen(
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
    ) = when (w.pin) {
        is SocketPin.Network -> Unit
        is SocketPin.Default ->
            when (ownership) {
                is SocketOwnership.Owned ->
                    conn.submit(
                        PathWork(
                            PathEvent.WantedAnew(MoveWanted(bind, prior, network, network, need = Need.Optional, asked = WantCause.Reopen)),
                        ),
                    )
                is SocketOwnership.Lent -> Unit
            }
    }

    /**
     * Any thread, after [start]: a second socket opens on [bind]'s address, on [network], assumed to have a round trip
     * of [prior], once the connection can probe the path from there; the connection migrates to it once the path
     * validates, the old socket carrying until then. A connection on a lent socket, or pinned to its radio's network, is
     * refused here, at once: no socket can replace the caller's, and a pinned one never leaves its network.
     */
    fun migrate(
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
        named: NetworkId = network,
        need: Need = Need.Required,
    ): MoveAsk =
        when (w.pin) {
            is SocketPin.Network -> PINNED_REFUSED
            is SocketPin.Default ->
                when (ownership) {
                    is SocketOwnership.Owned ->
                        MoveAsk.Asked.also { conn.submit(PathWork(PathEvent.Wanted(MoveWanted(bind, prior, network, named, need = need)))) }
                    is SocketOwnership.Lent -> LENT_REFUSED
                }
        }

    /** Any thread, after [start]: the network of [pin] stays attached, so where the options offer several paths one may be opened there ahead. */
    fun ahead(
        bind: PeerKey,
        prior: RttPrior,
        pin: SocketPin.Network,
    ) = when (w.options.multipath) {
        is QuicMultipath.Off -> Unit
        is QuicMultipath.OneSpare -> conn.submit(PathWork(PathEvent.Ahead(MoveWanted(bind, prior, pin.id, pin = pin, need = Need.Ahead))))
    }

    /** Any thread, after [start]: the standby link was let go, so a move onto it not yet carrying is given up. */
    fun unpinned() = conn.submit(UnpinnedWork(carried))

    /**
     * Any thread, after [start]: the path was read silent, so a second socket is wanted on a fresh port of [bind]'s
     * address, on [network], pinned as [pin] says; the connection opens it only if the path is still silent and no move
     * is open, and migrates as [migrate].
     */
    fun rebind(
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
        pin: SocketPin = SocketPin.Default,
        next: NextRung = NextRung.Same,
    ) = conn.submit(PathWork(PathEvent.NotAnswering(MoveWanted(bind, prior, network, network, pin, next = next))))

    private companion object {
        val LENT_REFUSED = MoveAsk.Refused(MoveRefusal.SocketLent)
        val PINNED_REFUSED = MoveAsk.Refused(MoveRefusal.Pinned)

        const val MAX_ALPN = 255
    }
}
