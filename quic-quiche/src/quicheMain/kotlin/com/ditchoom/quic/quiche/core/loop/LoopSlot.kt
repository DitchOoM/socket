package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.conn.Collected
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.SendsRefusedWork
import com.ditchoom.quic.quiche.core.conn.besideLostWork
import com.ditchoom.quic.quiche.core.conn.leftClosedWork
import com.ditchoom.quic.quiche.core.conn.notOpenedWork
import com.ditchoom.quic.quiche.core.conn.openedWork
import com.ditchoom.quic.quiche.core.conn.promotedWork
import com.ditchoom.quic.quiche.core.conn.socketGoneWork
import com.ditchoom.quic.quiche.core.conn.usableWork
import com.ditchoom.quic.quiche.core.demux.ServerPhase
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.observe.TraceSection
import com.ditchoom.quic.quiche.core.observe.traced
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.RefusalNews
import com.ditchoom.quic.quiche.core.sched.ServeStay
import com.ditchoom.quic.quiche.core.udp.CarryingRoom
import com.ditchoom.quic.quiche.core.udp.OnSocketLoss
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** A place among a loop's sockets, by its poller token: an endpoint, or empty. */
internal sealed interface LoopSlot {
    data object Empty : LoopSlot

    /** [endpoint]'s carrying socket: the slot that serves it. */
    class Taken(
        val endpoint: Endpoint,
    ) : LoopSlot

    /** One of [endpoint]'s sockets beside its carrying one, which the token names there: read here, served from its endpoint's own slot. */
    class Beside(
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
        is Route.Fixed -> conn.submitFromLoop(socketGoneWork(fault))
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
        is MoveFact.Moved -> conn.submitFromLoop(openedWork(fact.to))
        is MoveFact.Refused -> conn.submitFromLoop(notOpenedWork(fact.ticket, fact.why))
        is MoveFact.Promoted -> conn.submitFromLoop(promotedWork(fact.ticket))
        is MoveFact.BesideLost -> conn.submitFromLoop(besideLostWork(fact.ticket))
        is MoveFact.LeftClosed -> conn.submitFromLoop(leftClosedWork(fact.why))
        is MoveFact.OnNetwork -> conn.submitFromLoop(usableWork())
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
            conn.received(batch.bytesAt(i), batch.lengthAt(i), batch.fromAt(i), at, on)
        }
        is Route.Demux -> {
            traced(TraceSection.Demux) { demux.route(batch, out.batch, at, on) }
        }
    }
    batch.release()
}

/** Whether an endpoint is still on its loop after a serve. */
internal enum class Stay { Stays, Left }

/** Serves the route's connections into [out], a client's that waits for [room] into [beside]; the loop stays inside each until [sent]. */
internal fun Route.turn(
    out: SendBatch,
    beside: SendBatch,
    room: CarryingRoom,
): Collected =
    when (this) {
        is Route.Fixed -> conn.turn(out, beside, room)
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
 * Serves the route into [out]'s batch and hands it to [flush] until nothing more waits. The loop leaves the route's connections
 * only once that batch is empty, every datagram sent or dropped: datagrams a full socket refused keep them the loop's, and a
 * caller arriving meanwhile leaves its work for the loop, which sends them first once the socket is writable.
 *
 * While datagrams of a client wait for its carrying socket, as [room] says, each serve collects what leaves from its other sockets alone, which
 * [flushBeside] sends at once: what quiche has for the full one stays with quiche. What waits goes by [drop] once it was overtaken
 * ([Collected.Overtaken]).
 *
 * Work that keeps coming keeps the loop no longer than its bound ([ServeStay]): the loop's other connections have their turn, and the
 * route the next pass, which [port] is told of. The loop stays inside meanwhile, so nobody enters ahead of it.
 */
internal inline fun Route.serveAndSend(
    out: Outbox,
    port: LoopPort<LoopWork, ConnEnd>,
    room: (waiting: SendBatch) -> CarryingRoom,
    flush: (SendBatch) -> Unit,
    flushBeside: (SendBatch) -> Unit,
    drop: (SendBatch) -> Unit,
) {
    val send = out.batch()
    var served = 0
    var began = Nanos(0L)
    while (true) {
        val found = room(send)
        val waited = if (found == CarryingRoom.Open) 0 else send.pending
        val beside = if (found == CarryingRoom.Open) send else out.beside()
        val collected = turn(send, beside, found)
        // The readings the serves made: a second serve is common (an ACK that waited for the pass's reply), and costs no reading more.
        val at = turnedAt()
        if (served++ == 0) began = at
        val held = send.pending
        // What waited was offered before this serve: it is offered again only with something behind it.
        if (held > waited) flush(send)
        if (beside !== send && beside.pending > 0) flushBeside(beside)
        handedOver(held, send.pending)
        when {
            collected == Collected.HeldBack -> return
            collected == Collected.Overtaken -> {
                drop(send)
                // Lanes still on their way to the loop hold it back until the pass they bring.
                if (room(send) != CarryingRoom.Open) return
            }
            send.pending > 0 -> {
                if (this is Route.Demux || collected != Collected.MoreWaiting) return
                // What quiche has for other sockets, and its timer, are still to be asked: a batch that filled, or an ACK put off, kept them waiting.
                out.served()
            }
            else -> {
                // Only now may a caller enter and send: what the loop wrote is on the wire ahead of it.
                val left = sent()
                if (collected != Collected.MoreWaiting && left != Collected.MoreWaiting) return
            }
        }
        if (ServeStay.after(served, began, at) == ServeStay.Leaves) return port.poke()
    }
}
