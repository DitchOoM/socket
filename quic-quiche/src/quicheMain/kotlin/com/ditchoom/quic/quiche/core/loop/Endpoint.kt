package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.conn.Collected
import com.ditchoom.quic.quiche.core.demux.LastSends
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.TraceSection
import com.ditchoom.quic.quiche.core.observe.traced
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.sched.Shutdown
import com.ditchoom.quic.quiche.core.sched.SocketHealth
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.CarryingRoom
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftEnd
import com.ditchoom.quic.quiche.core.udp.LeftSocket
import com.ditchoom.quic.quiche.core.udp.OnSocketLoss
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import kotlinx.coroutines.Runnable

/**
 * A socket on a loop and where its datagrams go. Its [Seat] holds the loop's one record of which socket carries: a
 * client's [Carriage], or a server's [Carriage.Single]. Every change to it is a step [step] takes. The loop thread only.
 */
@LoopOnly
internal class Endpoint(
    val refs: SocketRefs,
    private val io: EndpointLinks,
    private val socket: SendPort,
    private val route: Route,
    /** Runs on the loop once the socket has left it, after the connection ended and its last output went out. */
    private val onLeft: Runnable,
    readiness: Readiness = Readiness.Polled,
    private val ownership: SocketOwnership = SocketOwnership.Owned,
) {
    var token = 0
        private set
    private var interest = WriteInterest.None

    /** The health the connection was last told of as lost: each socket's loss is told once. */
    private var lossTold: SocketHealth = socket.health()
    private val sockets = CarriageIo(io, refs, readiness)
    private val seat = if (route is Route.Fixed) Seat.OfClient(route) else Seat.OfServer()
    private val closing = SocketClose(io, socket)
    private val rest = route.receiveRest()
    private val out: Outbox = route.outbox()

    fun placed(
        token: Int,
        poller: Poller,
        seats: Loop,
    ) {
        this.token = token
        step(SocketEvent.Placed(ownership, route.firstNetwork(), route.firstPin()), poller, seats)
        io.placed()
    }

    /** What the poller made of the carrying socket: one it refuses would never be heard or have room, so it has failed. */
    fun watched(
        answer: PollerAnswer,
        poller: Poller,
        seats: Loop,
    ) = when (answer) {
        PollerAnswer.Taken -> Unit
        is PollerAnswer.Refused -> carryingThrew(Thrown(answer.failure), poller, seats)
    }

    /** The poller reports the socket polled as [at]: this endpoint's own token, or one beside it. */
    fun readable(at: Int) {
        if (at == token) return sockets.carryingReadable()
        onPolled(at) { it.input.mayHold() }
    }

    /**
     * Whether the io holds datagrams the poller will never signal: the loop's next pass must not wait. A server that reads
     * nothing until there is room for its answers leaves them there meanwhile.
     */
    fun hasBacklog(): Boolean = interest !== WriteInterest.Alone && sockets.backlog(seat.carriage())

    /** Each pass: the sockets being made are looked at, and once one is ready the connection told. */
    fun settle(
        poller: Poller,
        seats: Loop,
    ) = step(BesideEvent.Made, poller, seats)

    /** Whether [receive] asks the carrying socket for datagrams. */
    fun mayHold(): Boolean = sockets.mayHold()

    /** Receives what waits on the carrying socket and hands it to the route ([CarriageIo.receiveCarrying]). */
    fun receive(
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
        budget: ReceiveBudget,
        poller: Poller,
        seats: Loop,
    ) {
        if (rest.reading == Reading.Due) resume(poller, seats)
        // A dead socket has nothing more to give, and one that throws at each read would be read for ever.
        if (socket.health() is SocketHealth.Dead) return
        sockets.receiveCarrying(seat.carriage(), route, socket, batch, counts, clock, budget, rest.reading, seats.flight.ring)
        when (sockets.lastRead) {
            CarryingRead.Nothing -> Unit
            CarryingRead.Took -> rest.took()
            CarryingRead.FailedAfterSome -> {
                rest.took()
                pause(clock, poller)
            }
            CarryingRead.Failed -> pause(clock, poller)
        }
    }

    /** The poller would report the failed socket at once again: it is off the poller for the pause. */
    private fun pause(
        clock: LoopClock,
        poller: Poller,
    ) {
        poller.remove(token)
        rest.failed(clock.now())
    }

    private fun resume(
        poller: Poller,
        seats: Loop,
    ) {
        rest.resumed()
        if (carries() !== Carries.Live || socket.health() is SocketHealth.Dead) return
        watched(poller.add(refs.carrying, token), poller, seats)
        if (interest !== WriteInterest.None) watched(poller.interest(token, interest), poller, seats)
        sockets.carryingReadable()
    }

    /** Receives what waits on the socket beside the carrying one that is polled as [at], and hands it to the route. */
    fun receiveBeside(
        at: Int,
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
        poller: Poller,
        seats: Loop,
    ) = onPolled(at) {
        when (sockets.readBeside(it, route, batch, counts, clock)) {
            BesideRead.Read -> Unit
            BesideRead.Closed -> step(BesideEvent.BesideLost(it.held.ticket), poller, seats)
        }
    }

    /** [then] is done with the socket beside the carrying one that is polled as [at], if there is one. Read each pass: it allocates nothing. */
    private inline fun onPolled(
        at: Int,
        then: (BesideSocket.Polled) -> Unit,
    ) {
        val beside = seat.carriage().beside()
        for (i in beside.indices) {
            val one = beside[i]
            if (one is BesideSocket.Polled && one.token == at) return then(one)
        }
    }

    /** [then] is done with each socket a landing left. Read each pass: it allocates nothing. */
    private inline fun eachLeft(then: (BesideSocket.Left) -> Unit) {
        val beside = seat.carriage().beside()
        for (i in beside.indices) {
            val one = beside[i]
            if (one is BesideSocket.Left) then(one)
        }
    }

    /**
     * Sends what lanes still hold, then serves the connection and sends its output, leaving the connection only once
     * that output is sent or dropped ([serveAndSend]). Once the connection has ended the socket closes as [SocketClose] says.
     */
    fun serve(
        poller: Poller,
        seats: Loop,
        now: Nanos,
        port: LoopPort<LoopWork, ConnEnd>,
    ): Stay {
        noticeSocket(poller, seats)
        when (carries()) {
            Carries.Live -> socket.flushWaiting(seats.flight.ring, now)
            // Lanes handed over for a socket that sends no more are dropped, so none stays owed and holds its close.
            Carries.Dead, Carries.Gone -> socket.dropWaiting().let { }
        }
        val send = out.batch()
        // What a client's full socket refused goes first: whether it still waits decides what this serve asks quiche for.
        if (route is Route.Fixed && send.pending > 0) flush(send, seats, now)
        route.serveAndSend(
            out,
            port,
            room = { carryingRoom(it) },
            flush = { flush(it, seats, now) },
            flushBeside = { socket.flushBeside(it, seats.flight.ring, now) },
            drop = { socket.overtaken(it, seats.flight.ring, now) },
        )
        out.served()
        // No spare could keep what the socket refused: dropped, it holds no connection, and one with work again is served now.
        if (send.pending == 0 && route.sent() === Collected.MoreWaiting) port.poke()
        // Past the close point nothing a left socket holds matters: its drain ends.
        if (!route.runs()) eachLeft { step(BesideEvent.DrainOver(it.held.ticket), poller, seats) }
        noticeSocket(poller, seats)
        dropLate(send, now)
        if (route.ended() && (!out.holds() || carries() !== Carries.Live) && !socket.hasWaiting()) {
            when (carries()) {
                Carries.Gone -> Unit
                Carries.Live, Carries.Dead ->
                    // With lanes out, the last thread out wakes the loop to ask again, the lane bound at the latest.
                    when (closing.ask(now, port)) {
                        is Shutdown.Quiet -> {
                            step(SocketEvent.Leave, poller, seats)
                            closing.close()
                        }
                        is Shutdown.Closed -> step(SocketEvent.Leave, poller, seats)
                        is Shutdown.LanesOut, is Shutdown.Sending -> Unit
                    }
            }
            if (carries() === Carries.Gone) {
                left()
                return Stay.Left
            }
        }
        refreshInterest(poller, seats)
        lookAgain(now)
        return Stay.Stays
    }

    private fun flush(
        send: SendBatch,
        seats: Loop,
        now: Nanos,
    ) {
        when (carries()) {
            Carries.Live -> traced(TraceSection.SendBatch) { socket.flush(send, seats.flight.ring, now) }
            Carries.Dead, Carries.Gone -> send.took(send.pending)
        }
    }

    /** Whether datagrams of a client, those [waiting] or a lane's, wait for room on its carrying socket. A server's carries every connection. */
    private fun carryingRoom(waiting: SendBatch): CarryingRoom =
        when {
            route is Route.Demux || carries() !== Carries.Live -> CarryingRoom.Open
            waiting.pending > 0 -> socket.waitsForRoom()
            else -> socket.behindLanes()
        }

    /** What a stopped server's socket did not take by its drain bound is dropped and counted, so its close ends. */
    private fun dropLate(
        send: SendBatch,
        now: Nanos,
    ) {
        when (route) {
            is Route.Fixed -> Unit
            is Route.Demux ->
                when (route.demux.lastSends(now)) {
                    LastSends.Wait -> Unit
                    LastSends.Over -> {
                        route.demux.unsent(send.pending + socket.dropWaiting())
                        send.took(send.pending)
                    }
                }
        }
    }

    /**
     * The address of the socket [ticket] names is on [network] now. The socket stays: a socket on no named network takes
     * the name, one already on it tells its connection it can send, and one on another network is only looked at, a
     * socket that is gone being replaced, or ending its connection where [OnSocketLoss] says so. The connection moves to a new socket on a fresh port when its edge
     * asks ([com.ditchoom.quic.quiche.core.path.PathEvent.WantedAnew]). Nothing happens to a lent socket, nor once the connection
     * is past its close point: quiche holds its close on the socket it has.
     */
    fun rehome(
        poller: Poller,
        seats: Loop,
        ticket: SocketTicket,
        network: NetworkId,
        telling: Telling,
    ) {
        if (!route.runs()) return
        when (onLoss()) {
            OnSocketLoss.Ends -> step(SocketEvent.Rehome(ticket, network, telling), poller, seats)
            OnSocketLoss.Replaced -> {
                if (sockets.probe() == SocketProbe.Closed) {
                    socket.failed(SocketFault.Closed)
                    noticeSocket(poller, seats)
                } else {
                    step(SocketEvent.Rehome(ticket, network, telling), poller, seats)
                }
            }
        }
    }

    /**
     * A client's connection asks [event] of its sockets, or its close point passed; a ticket nothing holds is a no-op. An
     * event that closes the left socket while the connection runs reads it empty first, so a datagram already in its
     * receive buffer reaches the connection before the socket goes.
     */
    fun ask(
        event: Asked,
        poller: Poller,
        seats: Loop,
    ) {
        eachLeft { if (event.closes(it)) seats.readLeft(this, it, poller) }
        step(event, poller, seats)
    }

    private fun Asked.closes(left: BesideSocket.Left): Boolean =
        when (this) {
            is MoveEvent.OpenBeside -> true
            is MoveEvent.CloseBeside -> ticket == left.held.ticket
            is MoveEvent.KeepBeside, is BesideEvent.DrainOver -> false
        }

    /** Reads the [left] socket until it holds nothing, handing what it holds to the route ([CarriageIo.readBesideEmpty]). */
    fun readLeftEmpty(
        left: BesideSocket.Left,
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
    ) = sockets.readBesideEmpty(left, route, batch, counts, clock)

    /** The socket a landing left, [ticket], was closed as [why] says: the connection records it. */
    fun leftClosed(
        ticket: SocketTicket,
        why: LeftEnd,
    ) = route.told(MoveFact.LeftClosed(ticket, why))

    /**
     * The socket [ticket] names carries from now on and the connection is told; the one it leaves is read until an
     * event ends it, or, past the close point, when nothing it holds matters, closed at once.
     */
    fun promote(
        poller: Poller,
        seats: Loop,
        ticket: SocketTicket,
        left: LeftSocket = LeftSocket.ReadOnly,
    ) = step(MoveEvent.Promote(ticket, leftRead(left)), poller, seats)

    /** Whether the socket a landing leaves is read on: a dead one has nothing more to give, and the poller would report it for ever. */
    private fun leftRead(left: LeftSocket): LeftRead =
        when (socket.health()) {
            is SocketHealth.Live ->
                if (!route.runs()) {
                    LeftRead.None
                } else {
                    when (left) {
                        is LeftSocket.ReadOnly -> LeftRead.Kept
                        is LeftSocket.Open -> LeftRead.Spare(left.at)
                    }
                }
            is SocketHealth.Dead -> LeftRead.None
        }

    /** The io threw on the carrying socket, which is lost with it ([noticeSocket]). */
    fun carryingThrew(
        thrown: Thrown,
        poller: Poller,
        seats: Loop,
    ) {
        socket.failed(SocketFault.Unnamed(thrown))
        noticeSocket(poller, seats)
    }

    /** The io threw on the socket beside the carrying one that is polled as [at], which alone is lost. */
    fun besideThrew(
        at: Int,
        poller: Poller,
        seats: Loop,
    ) = onPolled(at) { step(BesideEvent.BesideLost(it.held.ticket), poller, seats) }

    /** The io threw as the sockets being made were looked at: they are lost, and the moves they were for refused. */
    fun makingThrew(
        poller: Poller,
        seats: Loop,
    ) {
        for (one in seat.carriage().beside()) {
            if (one is BesideSocket.Making) step(BesideEvent.BesideLost(one.held.ticket), poller, seats)
        }
    }

    /**
     * The loop stopped with [end], with this endpoint on it or before it joined: the connection ends, the socket is
     * closed now or by the last lane back, and the endpoint leaves whatever those steps threw.
     */
    fun loopEnded(
        end: ConnEnd,
        poller: Poller,
        seats: Loop,
    ) {
        try {
            endConn(end)
            if (carries() !== Carries.Gone) {
                step(SocketEvent.Leave, poller, seats)
                closing.stopped()
            }
        } finally {
            left()
        }
    }

    /** Off the loop: the output lets go, and the connection goes to its release whatever that threw. */
    private fun left() {
        rest.left()
        try {
            out.left()
        } finally {
            onLeft.run()
        }
    }

    /**
     * What becomes of the connection when its carrying socket fails for good now. Past the close point no other socket is asked for, but
     * one that is open beside it, or being made, still carries what the close has to flush.
     */
    private fun onLoss(): OnSocketLoss =
        when (route) {
            is Route.Demux -> OnSocketLoss.Ends
            is Route.Fixed ->
                if (route.runs()) {
                    route.onLoss
                } else {
                    if (seat.carriage().beside().any { it !is BesideSocket.Left }) route.onLoss else OnSocketLoss.Ends
                }
        }

    /**
     * A carrying socket that failed for good ends its connection only where nothing can replace it ([onLoss]). A client that
     * moves on its own lives on without a path: the socket is off the poller, what is sent on it is dropped, and the
     * connection is told once and asks for another socket, until its own idle timeout ends it.
     */
    private fun noticeSocket(
        poller: Poller,
        seats: Loop,
    ) {
        when (val health = socket.health()) {
            is SocketHealth.Live -> route.refused(socket.ledger.takeNews())
            is SocketHealth.Dead ->
                if (carries() === Carries.Live) {
                    when (onLoss()) {
                        OnSocketLoss.Ends -> step(SocketEvent.CarryingDied(ConnEnd.SocketFailed(health.fault)), poller, seats)
                        OnSocketLoss.Replaced ->
                            if (lossTold !== health) {
                                lossTold = health
                                poller.remove(token)
                                // Off the poller its write interest is gone with it: a closed socket's is never changed.
                                interest = WriteInterest.None
                                rest.left()
                                sockets.carryingLost()
                                route.lost(health.fault)
                            }
                    }
                }
        }
    }

    /**
     * The one place the seat changes: [event]'s step is taken, and what it says is told or ends the connection. A
     * server's seat has no socket beside the carrying one and takes no move: a client's event leaves it as it is.
     */
    private fun step(
        event: CarriageEvent,
        poller: Poller,
        seats: Loop,
    ) {
        val taken =
            when (seat) {
                is Seat.OfClient -> seat.take(event, sockets, poller, seats, this)
                is Seat.OfServer ->
                    when (event) {
                        is SocketEvent -> seat.take(event, sockets, poller, token)
                        is ClientEvent -> Step.Same
                    }
            }
        when (val step = taken) {
            is Step.Same -> Unit
            is Step.Moves -> told(step.fact, poller, seats)
            is Step.Ends -> endConn(step.end)
        }
    }

    private fun told(
        fact: MoveFact,
        poller: Poller,
        seats: Loop,
    ) {
        when (fact) {
            // The carrying token was off the poller, and its write interest with it; the rest its last socket took is over too.
            is MoveFact.Promoted -> {
                interest = WriteInterest.None
                rest.left()
                socket.replaced(fact.ticket)
            }
            is MoveFact.None, is MoveFact.Moved, is MoveFact.Refused, is MoveFact.BesideLost,
            is MoveFact.LeftClosed,
            is MoveFact.OnNetwork,
            -> Unit
        }
        route.told(fact)
        when (fact) {
            is MoveFact.Promoted -> tookOver(fact.polled, poller, seats)
            is MoveFact.None, is MoveFact.Moved, is MoveFact.Refused, is MoveFact.BesideLost,
            is MoveFact.LeftClosed,
            is MoveFact.OnNetwork,
            -> Unit
        }
    }

    /** The poller refused a socket of a promotion, if [polled] says so: the left one is read empty and closed, the carrying one has failed. */
    private fun tookOver(
        polled: TakenOver,
        poller: Poller,
        seats: Loop,
    ) {
        when (polled.leaves) {
            PollerAnswer.Taken -> Unit
            is PollerAnswer.Refused ->
                eachLeft {
                    if (it.held.ticket == polled.left) {
                        seats.readLeft(this, it, poller)
                        step(BesideEvent.BesideLost(polled.left), poller, seats)
                    }
                }
        }
        watched(polled.carries, poller, seats)
    }

    private fun endConn(end: ConnEnd) = route.endWith(end)

    private fun carries(): Carries = seat.carriage().carries()

    /** A resting socket is off the poller, so nothing tells of the room a waiting send needs: the loop comes back for it by itself. */
    private fun lookAgain(now: Nanos) {
        if (interest !== WriteInterest.None) rest.lookAgain(now)
    }

    private fun refreshInterest(
        poller: Poller,
        seats: Loop,
    ) {
        val wanted =
            when {
                carries() !== Carries.Live || socket.health() is SocketHealth.Dead -> WriteInterest.None
                !(out.holds() || socket.hasWaiting()) -> WriteInterest.None
                readsOn(seats.receive.limits) -> WriteInterest.Wanted
                else -> WriteInterest.Alone
            }
        if (wanted === interest) return
        interest = wanted
        watched(poller.interest(token, wanted), poller, seats)
    }

    /** Whether a pass reads the carrying socket while it is full: not a server whose answers might not fit ([CarriageIo.receiveCarrying]). */
    private fun readsOn(read: BatchLimits): Boolean =
        when (route) {
            is Route.Fixed -> true
            is Route.Demux -> route.out.batch.takesAnswersTo(read)
        }
}
