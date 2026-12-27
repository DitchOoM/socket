package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.conn.Collected
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.LeftClosedWork
import com.ditchoom.quic.quiche.core.conn.MoveRefusedWork
import com.ditchoom.quic.quiche.core.conn.MovedWork
import com.ditchoom.quic.quiche.core.conn.NetworkChange
import com.ditchoom.quic.quiche.core.conn.NetworkWork
import com.ditchoom.quic.quiche.core.conn.PromotedWork
import com.ditchoom.quic.quiche.core.conn.SecondLostWork
import com.ditchoom.quic.quiche.core.conn.SendsRefusedWork
import com.ditchoom.quic.quiche.core.conn.SocketLostWork
import com.ditchoom.quic.quiche.core.demux.ServerPhase
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.observe.TraceSection
import com.ditchoom.quic.quiche.core.observe.traced
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.RefusalNews
import com.ditchoom.quic.quiche.core.sched.ServeStay
import com.ditchoom.quic.quiche.core.udp.OnSocketLoss
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** Which of an endpoint's sockets a poller slot reports: the carrying one, or the second one opened beside it. */
internal enum class Via { Carrying, Probing }

/** A place in a loop's socket table: an endpoint, or empty. */
internal sealed interface LoopSlot {
    data object Empty : LoopSlot

    /** [endpoint]'s carrying socket: the slot that serves it. */
    class Taken(
        val endpoint: Endpoint,
    ) : LoopSlot

    /** [endpoint]'s second socket, the one its [Via.Probing] names: read here, served from its endpoint's own slot. */
    class Second(
        val endpoint: Endpoint,
    ) : LoopSlot
}

/** Where an endpoint's datagrams go. */
internal sealed interface Route {
    /**
     * A client's own connected socket carries exactly one connection, whose output collects in [out]; which socket
     * carries is published to [carried].
     */
    class Fixed(
        val conn: Conn,
        val out: Outbox,
        val carried: CarriedCell,
        val rest: ReceiveRest,
        /** What becomes of the connection when its carrying socket fails for good. */
        val onLoss: OnSocketLoss = OnSocketLoss.Ends,
    ) : Route

    /**
     * A server's unconnected socket carries every connection it accepted. Its receive phase answers datagrams into [out],
     * so the batch is the socket's own.
     */
    class Demux(
        val demux: com.ditchoom.quic.quiche.core.demux.Demux,
        val out: OwnBatch,
        val rest: ReceiveRest,
    ) : Route
}

/** The carrying socket failed for good, as [fault] says: a client's connection is told, and asks for another. */
internal fun Route.lost(fault: SocketFault) =
    when (this) {
        is Route.Fixed -> conn.submitFromLoop(SocketLostWork(fault))
        is Route.Demux -> Unit
    }

/** How long the carrying socket is left alone when reading it fails. */
internal fun Route.receiveRest(): ReceiveRest =
    when (this) {
        is Route.Fixed -> rest
        is Route.Demux -> rest
    }

/** How the first socket is pinned: as a client's connect opened it, which its cell first reads; a server's on the default route. */
internal fun Route.firstPin(): SocketPin =
    when (this) {
        is Route.Fixed -> carried.read().pin
        is Route.Demux -> SocketPin.Default
    }

/** Whether the connection, or the server, this route carries has ended. */
internal fun Route.ended(): Boolean =
    when (this) {
        is Route.Fixed -> conn.life() is Life.Ended
        is Route.Demux -> demux.phase() == ServerPhase.Stopped
    }

/** The network a client's first socket opened on, as its connect published it; a server's names none. */
internal fun Route.firstNetwork(): NetworkId =
    when (this) {
        is Route.Fixed -> carried.read().network
        is Route.Demux -> NetworkId.Unidentified
    }

/** Whether the connection this route carries runs, before its close point; a server's until it stopped. */
internal fun Route.runs(): Boolean =
    when (this) {
        is Route.Fixed -> conn.life() is Life.Running
        is Route.Demux -> demux.phase() != ServerPhase.Stopped
    }

/** Where the route's output collects. */
internal fun Route.outbox(): Outbox =
    when (this) {
        is Route.Fixed -> out
        is Route.Demux -> out
    }

/** Ends every connection this route carries with [end]. */
internal fun Route.endWith(end: ConnEnd) =
    when (this) {
        is Route.Fixed -> conn.endWithLoop(end)
        is Route.Demux -> demux.endAll(end)
    }

/** A client's connection is told what a step of its endpoint's carriage did; a server's route has no move. */
internal fun Route.told(fact: MoveFact) {
    val conn =
        when (this) {
            is Route.Fixed -> conn
            is Route.Demux -> return
        }
    when (fact) {
        is MoveFact.None -> Unit
        is MoveFact.Moved -> conn.submitFromLoop(MovedWork(fact.to))
        is MoveFact.Refused -> conn.submitFromLoop(MoveRefusedWork(fact.ticket, fact.why))
        is MoveFact.Promoted -> conn.submitFromLoop(PromotedWork(fact.ticket))
        is MoveFact.SecondLost -> conn.submitFromLoop(SecondLostWork(fact.ticket))
        is MoveFact.LeftClosed -> conn.submitFromLoop(LeftClosedWork(fact.ticket, fact.why))
        is MoveFact.OnNetwork -> conn.submitFromLoop(NetworkWork(NetworkChange.Usable))
    }
}

/**
 * Loop thread, at each look at a live socket: the news that the network refused the first datagram it was handed, by
 * the loop's flush, a lane it flushed or a caller's own send, goes to a client's connection to judge.
 */
internal fun Route.refused(news: RefusalNews) =
    when (news) {
        RefusalNews.None -> Unit
        RefusalNews.Due ->
            when (this) {
                is Route.Fixed -> conn.submitFromLoop(SendsRefusedWork())
                is Route.Demux -> Unit
            }
    }

/** The datagrams of one read on the socket [on] names, in a receive phase that began [at]. */
internal fun Route.deliver(
    batch: ReceiveBatch,
    at: Nanos,
    on: SocketTicket,
) {
    when (this) {
        is Route.Fixed -> for (i in 0 until batch.count) {
            conn.received(batch.bufferAt(i).bytes, batch.lengthAt(i), batch.fromAt(i), at, on)
        }
        is Route.Demux -> {
            traced(TraceSection.Demux) { demux.route(batch, out.batch, at, on) }
        }
    }
    batch.release()
}

/** Whether an endpoint is still on its loop after a serve. */
internal enum class Stay { Stays, Left }

/** Serves the route's connections into [out]; the loop stays inside each until [sent]. */
internal fun Route.turn(out: SendBatch): Collected =
    when (this) {
        is Route.Fixed -> conn.turn(out)
        is Route.Demux -> demux.turn(out)
    }

/** The clock's reading the last [turn] made, before [sent]: a caller may be inside after. */
internal fun Route.turnedAt(): Nanos =
    when (this) {
        is Route.Fixed -> conn.turnedAt()
        is Route.Demux -> demux.turnedAt()
    }

/** The [held] datagrams [turn] wrote were handed to the socket, which left [refused] of them: a client's connection records whether it has room. */
internal fun Route.handedOver(
    held: Int,
    refused: Int,
) = when (this) {
    is Route.Fixed -> conn.handedOver(held, refused)
    is Route.Demux -> Unit
}

/** What [turn] wrote was sent: the loop leaves the route's connections; [Collected.MoreWaiting] when one has work again. */
internal fun Route.sent(): Collected =
    when (this) {
        is Route.Fixed -> conn.sent()
        is Route.Demux -> demux.sent()
    }

/**
 * Serves the route into [send] and hands it to [flush] until nothing more waits. The loop leaves the route's connections
 * only once [send] is empty, every datagram sent or dropped: datagrams a full socket refused keep them the loop's, and a
 * caller arriving meanwhile leaves its work for the loop, which sends them first once the socket is writable.
 *
 * Work that keeps coming keeps the loop no longer than its bound ([ServeStay]): the loop's other connections have their turn, and the
 * route the next pass, which [port] is told of. The loop stays inside meanwhile, so nobody enters ahead of it.
 */
internal inline fun Route.serveAndSend(
    send: SendBatch,
    port: LoopPort<LoopWork, ConnEnd>,
    flush: () -> Unit,
) {
    var served = 0
    var began = Nanos(0L)
    while (true) {
        val collected = turn(send)
        // The readings the serves made: a second serve is common (an ACK that waited for the pass's reply), and costs no reading more.
        val at = turnedAt()
        if (served++ == 0) began = at
        val held = send.pending
        if (held > 0) flush()
        handedOver(held, send.pending)
        if (send.pending > 0) return
        // Only now may a caller enter and send: what the loop wrote is on the wire ahead of it.
        val left = sent()
        if (collected != Collected.MoreWaiting && left != Collected.MoreWaiting) return
        if (ServeStay.after(served, began, at) == ServeStay.Leaves) return port.poke()
    }
}
