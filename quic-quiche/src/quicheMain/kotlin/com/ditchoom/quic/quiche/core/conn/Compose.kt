package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.RefusedInHandshake
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.ConnLife
import com.ditchoom.quic.quiche.core.life.Linger
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.ServerCheckedBy
import com.ditchoom.quic.quiche.core.life.ServerProof
import com.ditchoom.quic.quiche.core.life.localStall
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.path.ClientPaths
import com.ditchoom.quic.quiche.core.path.IdIssuer
import com.ditchoom.quic.quiche.core.path.IdsRetired
import com.ditchoom.quic.quiche.core.path.IdsWanted
import com.ditchoom.quic.quiche.core.path.NetworkWatch
import com.ditchoom.quic.quiche.core.path.ServerPaths
import com.ditchoom.quic.quiche.core.path.SilenceRule
import com.ditchoom.quic.quiche.core.path.SinglePath
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.sched.Entrant
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SockAddr
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.trace.TraceCapture
import com.ditchoom.quic.quiche.trace.recordOr
import com.ditchoom.sansio.SystemEntropy

/** The memory one connection is built with: what its loop's connections share, and its own ALPN scratch. */
internal class ConnMemory(
    val shared: LoopMemory,
    val factory: BufferFactory,
    /** Where the negotiated ALPN is copied at establishment. */
    val alpn: NativeBytes,
)

/** Which end of a connection this is, with what that end alone needs. */
internal sealed interface ConnSide {
    /**
     * A client draws the ids it hands its peer from [ids], offered quiche [offer] before its first flight, and copies
     * its server's session ticket through one of its loop's [scratch] slots; what it took from its stores, [kept], goes
     * back if it never sent; its server's NEW_TOKEN token goes to [tokens]; its loop's sockets are asked through [ask]; a handshake
     * the system refused every send of is judged by [access]; its server's certificates are copied at completion as
     * [chain] says, and it is checked by whom [checkedBy] says; one that the handshake refused is told of by [refused]; its path's silence is watched as [silence] says; its 0-RTT bytes are kept for a replay as [early] says.
     */
    class Client(
        val ids: SystemEntropy,
        val offer: Offer,
        val scratch: FixedPool<SessionScratch>,
        val kept: KeptTicket,
        val tokens: TokenHome,
        val ask: (SocketAsk) -> Unit,
        val access: SendsAccess,
        val chain: ChainSource,
        val silence: SilenceRule,
        val early: EarlyPlan,
        val checkedBy: ServerCheckedBy,
        val refused: RefusedInHandshake = RefusedInHandshake.Nobody,
        val ticket: TicketSeen = TicketSeen.NotYet,
    ) : ConnSide

    /** A server hands its peer the ids its loop routes to it; its client's certificates are copied at completion as [chain] says. */
    class Server(
        val chain: ChainSource,
    ) : ConnSide
}

/**
 * Where a connection's datagrams go and come from, and how it is recorded; [on] names the socket its first datagram
 * arrived on, which its first path's replies leave by: a client's own first socket, or the server socket the Initial
 * that started it arrived on.
 */
internal class ConnAddress(
    val peer: SockAddr,
    val local: SockAddr,
    val peerKey: PeerKey,
    val localKey: PeerKey,
    val target: SendTarget,
    val on: SocketTicket,
)

/** The only place a variant or a component of a connection is constructed. */
internal fun buildConn(
    rules: SlotRules,
    q: QuicheConnRef,
    side: ConnSide,
    address: ConnAddress,
    memory: ConnMemory,
    flight: FlightSize,
    capture: TraceCapture,
    qlog: Qlog,
    port: LoopPort<LoopWork, ConnEnd>,
    socket: SendPort,
    clock: LoopClock,
    time: QuicheTime,
    sink: ConnSink,
    loopEntrant: Entrant,
    counts: ConnCounts,
    /** The endpoint's tally of connections not yet released: this connection's release counts itself in it. */
    ledger: ConnLedger,
): Conn =
    q.recordedAround(
        capture,
        ConnFlight(flight, memory.shared.arena, address.peerKey, capture, flightOrigin(capture, clock.now()), clock, counts.facts),
        side.role(),
        address,
        rules.handshake,
        clock,
    ) { seen, recorder ->
        seen.composedAround(SinglePath(seen, address.peer, address.local, address.target), qlog) { first ->
            composed(
                rules,
                seen,
                side,
                address,
                memory,
                recorder,
                qlog,
                port,
                socket,
                clock,
                TurnClock(TurnTime.of(time, clock), clock),
                sink,
                loopEntrant,
                counts,
                ledger,
                first,
            )
        }
    }

private fun composed(
    rules: SlotRules,
    q: QuicheConnRef,
    side: ConnSide,
    address: ConnAddress,
    memory: ConnMemory,
    flight: ConnFlight,
    qlog: Qlog,
    port: LoopPort<LoopWork, ConnEnd>,
    socket: SendPort,
    clock: LoopClock,
    turnClock: TurnClock,
    sink: ConnSink,
    loopEntrant: Entrant,
    counts: ConnCounts,
    ledger: ConnLedger,
    first: SinglePath,
): Conn {
    val chosen =
        ConnSlots(
            pacing =
                when (val r = rules.pacing) {
                    is PacingRule.Unpaced -> Pacing.Unpaced
                    is PacingRule.ByQuiche ->
                        when (turnClock.base()) {
                            is ClockBase.Libquiche -> Pacing.ByQuiche(Pacer(r, turnClock.firstVerdict(), earlyFlightOf(side, q)))
                            is ClockBase.Own -> Pacing.Unpaced
                        }
                },
            ack =
                when (val r = rules.ack) {
                    is AckRule.Immediate -> AckCadence.Immediate
                    is AckRule.UntilPassEnds -> AckCadence.UntilPassEnds(SamePassHold())
                    is AckRule.AcrossTurns -> AckCadence.AcrossTurns(AckHold(r))
                },
            paths =
                when (side) {
                    is ConnSide.Client ->
                        Paths.Client(
                            ClientPaths(
                                q,
                                first,
                                memory.factory,
                                IdIssuer(memory.factory, flight.actions),
                                side.ids,
                                { info, made -> q.freeInfo(info, made) },
                                side.ask,
                                side.silence,
                                NetworkWatch(clock.now(), rules.idle),
                            ),
                        )
                    is ConnSide.Server ->
                        Paths.Server(
                            ServerPaths(
                                q,
                                first,
                                address.peerKey,
                                address.localKey,
                                address.on,
                                memory.factory,
                                IdIssuer(memory.factory, flight.actions),
                                IdsWanted(),
                                IdsRetired(),
                                { info, made -> q.freeInfo(info, made) },
                            ),
                            NetworkWatch(clock.now(), rules.idle),
                        )
                },
            resumption =
                when (side) {
                    is ConnSide.Client ->
                        Resumption.Client(
                            ClientSession(q, side.offer, side.scratch, side.kept, side.tokens, side.chain, side.ticket),
                            side.early,
                        )
                    is ConnSide.Server -> Resumption.Server(ServerSession(q, rules.earlyData))
                },
            datagrams =
                when (val r = rules.datagrams) {
                    is DatagramRule.Off -> Datagrams.Off
                    is DatagramRule.On ->
                        Datagrams.On(
                            DatagramBox(q, r.bound, r.incoming, memory.factory, counts, side.datagramGate()),
                            r.sender(q, memory.factory, clock, counts),
                        )
                },
            keepAlive =
                when (val r = rules.keepAlive) {
                    is KeepAliveRule.Off -> KeepAlive.Off
                    is KeepAliveRule.Every -> KeepAlive.Every(KeepAliveTimer(q, r.intervalNanos))
                },
            qlog = qlog,
        )
    val parts =
        ConnParts(
            role = side.role(),
            life =
                ConnLife(
                    q,
                    Linger(memory.factory, counts),
                    rules.close,
                    memory.factory,
                    flight.actions,
                    ServerProof(side.checkedBy()),
                    side.refused(),
                ) { ConnEnd.IdleTimeout(port.localStall(clock.now())) },
            handshake = Handshake(q, rules.handshake, clock.now().value, memory.alpn, side.chainSource(), memory.factory, counts.facts),
            streams =
                StreamTable(
                    q,
                    StreamIo(q, flight.actions, counts.facts),
                    side.role(),
                    memory.shared.drains,
                    side.earlyCopy(),
                    SendBook(),
                ),
            timer = ConnTimer(q, port, WakeSink(), counts.timer),
            ingress = Ingress(q, memory.shared, memory.factory, counts, turnClock),
            egress = Egress(q, counts, turnClock),
            release = Release(q, qlog, sink, ledger),
            flight = flight,
            inbox = WorkInbox(),
            slots = chosen,
            sink = sink,
            ackReads = AckHoldReads(q),
            sends = socket.ledger,
            access =
                when (side) {
                    is ConnSide.Client -> side.access
                    is ConnSide.Server -> SendsAccess.NeverDenied
                },
            endHold = EndHold(StreamIo(q, flight.actions, counts.facts), memory.factory),
            room = ReceiveRoom(q),
        )
    return Conn(
        Turn(parts, turnClock, port),
        port,
        socket,
        turnClock,
        loopEntrant,
        counts,
        RestList.OfLoop(memory.shared.reads, port, clock),
    )
}

/**
 * What the connection's flight recording counts from, read at [now] on the loop's clock: the trace recorder's origin when
 * a trace is on, so the datagrams it records and the states the recorder stamps share one timeline; [now] when it is off.
 */
private fun flightOrigin(
    capture: TraceCapture,
    now: Nanos,
): Long = capture.recordOr(now.value) { now.value - it.now().inWholeNanoseconds }

/** A server's datagrams wait for its handshake: one sent as 0-RTT reaches no receiver of a handshake that never completes. */
private fun ConnSide.datagramGate(): DatagramGate =
    when (this) {
        is ConnSide.Client -> DatagramGate.Open
        is ConnSide.Server -> DatagramGate.UntilHandshake
    }

private fun ConnSide.refused(): RefusedInHandshake =
    when (this) {
        is ConnSide.Client -> refused
        is ConnSide.Server -> RefusedInHandshake.Nobody
    }

private fun ConnSide.chainSource(): ChainSource =
    when (this) {
        is ConnSide.Client -> chain
        is ConnSide.Server -> chain
    }

private fun ConnSide.checkedBy(): ServerCheckedBy =
    when (this) {
        is ConnSide.Client -> checkedBy
        is ConnSide.Server -> ServerCheckedBy.Nobody
    }

private fun ConnSide.earlyCopy(): EarlyCopy =
    when (this) {
        is ConnSide.Client -> early.copy()
        is ConnSide.Server -> EarlyCopy.Off
    }

private fun ConnSide.role(): QuicRole =
    when (this) {
        is ConnSide.Client -> QuicRole.Client
        is ConnSide.Server -> QuicRole.Server
    }

/** A client's 0-RTT flight leaves unpaced; a server's datagrams are all paced. */
private fun earlyFlightOf(
    side: ConnSide,
    q: QuicheConnRef,
): EarlyFlight =
    when (side) {
        is ConnSide.Client -> EarlyFlight(EarlySource.Quiche(q))
        is ConnSide.Server -> EarlyFlight(EarlySource.None)
    }
