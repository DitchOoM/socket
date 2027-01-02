package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.CallerCounts
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.GateState
import com.ditchoom.quic.quiche.core.observe.HandOffOutcome
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.CarryingRoom
import com.ditchoom.quic.quiche.core.udp.DatagramFault
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.Offer
import com.ditchoom.quic.quiche.core.udp.OnSocketLoss
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendFault
import com.ditchoom.quic.quiche.core.udp.SendRefusal
import com.ditchoom.quic.quiche.core.udp.SocketErrors
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Whose

/** What a refused receive was: one the socket or its datagrams have a name for, or one nobody knows, on a socket that lives. */
internal enum class ReadFault { Told, Unnamed }

/**
 * The any-thread face of a socket. Every send and receive failure goes through [SocketErrors] here, so a refusal
 * means one thing on every path: a full socket waits, a datagram's own error drops that datagram, an error for an earlier
 * one has it offered once more, and a socket's end moves its health to Dead once and hands the loop one preallocated [died] work.
 *
 * Threads other than the loop send in place from a lane of their own ([takeLane], [sendInPlace]); when the socket
 * is full the lane goes to the loop, which sends it from [flushWaiting]. A connection's datagrams leave in the order it
 * wrote them, so in packet-number order: nothing is sent while a lane handed over earlier still holds datagrams
 * ([LanesOwed]), the loop's batch and a later caller's lane alike. The loop uses [flush], [flushWaiting], [adopt] and
 * [receiveFailed]; every other function is for any thread.
 *
 * Each send records, in the flight ring of the thread sending (the loop's, or the connection a caller is inside), every
 * datagram's answer ([FlightRing.handOff]) and each move of the send gate ([FlightRing.sendGate]): a refusal for want
 * of room closes it, the next datagram taken opens it. A send is recorded at the time its sender already read for its
 * pass or turn, never before its datagram was written: the clock is not read again for it.
 */
internal class SendPort(
    private val io: EndpointLinks,
    private val port: LoopPort<LoopWork, ConnEnd>,
    private val lanes: CallerLanes,
    private val died: LoopWork,
    private val loopCounts: LoopCounts,
    private val callerCounts: CallerCounts,
    private val hurry: Hurry = Hurry.Nobody,
    /** What the loss of this socket is to what it carries. */
    private val onLoss: OnSocketLoss = OnSocketLoss.Ends,
) {
    private val errors = SocketErrors(io::probe)
    private val health = HealthCell()
    private val room = SendGateCell()

    /** What this socket's sends have come to. */
    val ledger = SendLedger()
    private val tally = SendTally(ledger, loopCounts, callerCounts, port)
    private val gate = LaneGate()
    private val waiting = WaitingLanes()
    private val owed = LanesOwed()
    private val handOffs: Array<AdoptLane> =
        when (lanes) {
            is CallerLanes.None -> emptyArray()
            is CallerLanes.Of -> Array(lanes.pool.size) { AdoptLane(this, lanes.pool[it]) }
        }

    fun health(): SocketHealth = health.view()

    /** Any thread: whether its sends wait for room, as the last send found it. */
    fun room(): GateState = room.now()

    /**
     * A lane for a thread that is not the loop to send from, or [LaneTake.None]: then the loop does the sending. A
     * shut socket lends none.
     */
    fun takeLane(): LaneTake =
        when (lanes) {
            is CallerLanes.None -> LaneTake.None
            is CallerLanes.Of ->
                when (gate.reserve()) {
                    Lend.Shut -> LaneTake.None
                    Lend.Lent ->
                        lanes.pool.take({ it }, {
                            laneBack()
                            LaneTake.None
                        })
                }
        }

    fun returnLane(lane: CallerSend) =
        when (lanes) {
            is CallerLanes.None -> Unit
            is CallerLanes.Of -> {
                lanes.pool.give(lane)
                laneBack()
            }
        }

    /**
     * Loop thread: the socket lends no more lanes. [Shutdown.Quiet] when none is out: nothing but the loop can send,
     * and the loop closes the socket now. Otherwise the last lane back wakes the loop to ask again, or, for
     * [Closer.LastLane], closes the socket itself.
     */
    fun shut(closer: Closer): Shutdown = gate.shut(closer)

    /**
     * Loop thread, once lanes stalled past their bound: no lane calls the socket any more, back or not. A lane that
     * sends later gets [LaneSent.Cut] without reaching the socket. [Shutdown.Quiet] when no thread is inside a send:
     * the loop closes the socket now. Otherwise the last thread out of its send wakes the loop, or, for
     * [Closer.LastLane], closes the socket itself.
     */
    fun cut(closer: Closer): Shutdown {
        loopCounts.cutLanes()
        return gate.cut(closer)
    }

    /** Diagnostics and tests: lanes lent and not yet back. */
    fun lanesOut(): Int = gate.lanesOut()

    /**
     * Any thread holding [lane], inside the connection whose [flight] records the send at [now], its turn's time: hands
     * what it collected to the network, unless the socket was cut from its lanes.
     */
    fun sendInPlace(
        lane: CallerSend,
        flight: FlightRing,
        now: Nanos,
    ): LaneSent {
        when (gate.enterSend()) {
            SendEntry.Entered -> Unit
            SendEntry.Cut -> {
                callerCounts.cut()
                lane.batch.took(lane.batch.pending)
                return LaneSent.Cut
            }
        }
        val flushed =
            when (owed.ahead()) {
                LanesAhead.None -> drive(lane.batch, Who.Caller, flight, now.value)
                // An earlier lane of this connection may wait: this one goes behind it, whatever room the socket has.
                LanesAhead.Waiting -> waits(lane.batch, Who.Caller, flight, now.value)
            }
        lastOut(gate.leaveSend())
        return when (flushed) {
            Flushed.Sent -> LaneSent.Sent
            Flushed.Dead -> LaneSent.SocketDied
            Flushed.Full -> {
                callerCounts.deferred()
                owed.handedOver()
                port.submit(handOffs[lane.index])
                LaneSent.Deferred
            }
        }
    }

    /**
     * Loop thread: sends what lanes still hold, then [batch] once no lane holds datagrams ahead of it ([Flushed.Full]
     * while one does); recorded in the loop's [flight] at [now], its pass's time.
     */
    fun flush(
        batch: SendBatch,
        flight: FlightRing,
        now: Nanos,
    ): Flushed =
        when (flushWaiting(flight, now)) {
            Flushed.Full -> waits(batch, Who.Loop, flight, now.value)
            // A dead socket's lanes were dropped; what [batch] holds for a second socket still leaves.
            Flushed.Dead, Flushed.Sent ->
                when (owed.ahead()) {
                    LanesAhead.None -> drive(batch, Who.Loop, flight, now.value)
                    LanesAhead.Waiting -> waits(batch, Who.Loop, flight, now.value)
                }
        }

    /**
     * Loop thread: what [batch] holds leaves from sockets beside the carrying one alone, collected while the carrying one has no room. Nothing of
     * it stays, and the send gate, which is the carrying socket's, does not move.
     */
    fun flushBeside(
        batch: SendBatch,
        flight: FlightRing,
        now: Nanos,
    ) {
        waits(batch, Who.Loop, flight, now.value)
        batch.took(batch.pending)
    }

    /**
     * Loop thread: [batch] and the lanes that wait hold only what quiche has sent anew since, or will: dropped, each recorded as
     * [HandOffOutcome.Overtaken].
     */
    fun overtaken(
        batch: SendBatch,
        flight: FlightRing,
        now: Nanos,
    ) {
        while (true) {
            val lane = waiting.oldest()
            if (lane !is CallerSend) break
            flight.overtaken(lane.batch, now.value)
            finishOldest(lane)
        }
        flight.overtaken(batch, now.value)
    }

    /** Any thread: whether lanes hold datagrams ahead of whatever is written now for the socket that carries. */
    fun behindLanes(): CarryingRoom = if (hasWaiting()) waitsForRoom() else CarryingRoom.Open

    /** Any thread: datagrams wait for room on the socket that carries; a dead one gets none, so nothing waits for it. */
    fun waitsForRoom(): CarryingRoom =
        when (val on = health.view()) {
            is SocketHealth.Live -> CarryingRoom.waitsOn(on.ticket)
            is SocketHealth.Dead -> CarryingRoom.Open
        }

    /**
     * Loop thread: sends what lanes still hold, oldest lane first, until the socket is full again; recorded in [flight]
     * at [now], the pass's time.
     */
    fun flushWaiting(
        flight: FlightRing,
        now: Nanos,
    ): Flushed {
        while (true) {
            val lane = waiting.oldest()
            if (lane !is CallerSend) return Flushed.Sent
            when (val result = drive(lane.batch, Who.Loop, flight, now.value)) {
                Flushed.Full -> return result
                Flushed.Sent -> finishOldest(lane)
                Flushed.Dead -> return result.also { dropWaiting() }
            }
        }
    }

    /**
     * Loop thread, once the socket died or left the loop: every lane it holds is dropped and back, so none stays owed
     * for a socket that sends no more. How many datagrams they held.
     */
    fun dropWaiting(): Int {
        var dropped = 0
        while (true) {
            val lane = waiting.oldest()
            if (lane !is CallerSend) return dropped
            dropped += lane.batch.pending
            lane.batch.took(lane.batch.pending)
            finishOldest(lane)
        }
    }

    /** The oldest lane, [lane], is sent or dropped: it is no longer owed, and goes back to the pool. */
    private fun finishOldest(lane: CallerSend) {
        waiting.removeOldest()
        owed.finished()
        returnLane(lane)
    }

    /** Loop thread, from [AdoptLane]: [lane] holds datagrams to send when the socket can take them. */
    fun adopt(lane: CallerSend) = waiting.add(lane)

    /** Whether lanes handed to the loop, taken by it or on their way, still hold datagrams for the socket. */
    fun hasWaiting(): Boolean = owed.ahead() == LanesAhead.Waiting

    /** Loop thread: a receive was refused for [refusal]. */
    fun receiveFailed(refusal: DatagramRefusal): ReadFault {
        loopCounts.receiveFailed()
        val on = health.view()
        return when (val fault = errors.classify(refusal)) {
            is SendFault.Socket -> ReadFault.Told.also { die(on, fault.fault) }
            is SendFault.Full, is SendFault.Replaced -> ReadFault.Told
            is SendFault.Datagram -> {
                heard(fault)
                if (fault.why == DatagramFault.Unnamed && on is SocketHealth.Live) ReadFault.Unnamed else ReadFault.Told
            }
        }
    }

    /** A datagram's fault, heard on a send or a receive: port unreachable is the network's hint that this address is closed. */
    private fun heard(fault: SendFault.Datagram) {
        when (fault.refusal) {
            is SendRefusal.PortUnreachable -> hurry.portUnreachable()
            is SendRefusal.TooLarge, is SendRefusal.NetworkUnreachable, is SendRefusal.HostUnreachable,
            is SendRefusal.NoBufferSpace, is SendRefusal.PermissionDenied, is SendRefusal.Unnamed,
            -> Unit
        }
    }

    /**
     * Whether a network refusal came from a socket that says it is closed (a Network.framework connection that ended with its
     * network): where another one can carry it is lost now. Asked of a refused send only.
     */
    private fun goneFor(fault: SendFault.Datagram): Boolean =
        onLoss == OnSocketLoss.Replaced && fault.refusal is SendRefusal.NetworkUnreachable && io.probe() == SocketProbe.Closed

    private fun drive(
        batch: SendBatch,
        who: Who,
        flight: FlightRing,
        now: Long,
    ): Flushed {
        var end = Flushed.Sent
        while (batch.pending > 0) {
            val before = batch.pending
            val on = health.view()
            when (val sent = io.send(batch)) {
                is BatchSent.All -> {
                    room.handedOff(batch, before, on, flight, now)
                    tally.sent(who, before)
                    batch.took(before)
                }
                is BatchSent.UpTo -> end = refused(batch, sent.taken, errors.classify(sent.why), end, on, who, flight, now)
                is BatchSent.Replaced -> end = refused(batch, sent.taken, SendFault.Replaced, end, on, who, flight, now)
            }
            if (end == Flushed.Full) return waits(batch, who, flight, now)
        }
        return end
    }

    /**
     * [batch] has to wait for the socket that carries: what it holds for other sockets leaves now. The one way a batch is left waiting, so one
     * that waits only ever holds datagrams of the socket it waits for.
     */
    private fun waits(
        batch: SendBatch,
        who: Who,
        flight: FlightRing,
        now: Long,
    ): Flushed {
        io.sendBesides(batch).fold(
            oneSocket = { },
            sentAllBut = { carrying ->
                val held = batch.pending
                var kept = 0
                for (n in 0 until held) {
                    if (batch.socketOf(n) == carrying) batch.moveUp(n, kept++) else flight.handOffOf(batch, n, HandOffOutcome.Sent, now)
                }
                batch.keepFirst(kept)
                tally.sent(who, held - kept)
            },
        )
        return if (batch.pending == 0) Flushed.Sent else Flushed.Full
    }

    /** The network took [taken] datagrams of [batch] and refused the next, which [fault] says; what the batch has come to, [so] far. */
    private fun refused(
        batch: SendBatch,
        taken: Int,
        fault: SendFault,
        so: Flushed,
        on: SocketHealth,
        who: Who,
        flight: FlightRing,
        now: Long,
    ): Flushed {
        room.handedOff(batch, taken, on, flight, now)
        flight.handOffOf(batch, taken, outcomeOf(fault), now)
        tally.sent(who, taken)
        batch.took(taken)
        if (who == Who.Loop) loopCounts.refused()
        return when (fault) {
            is SendFault.Full, is SendFault.Replaced -> {
                if (room.close() == GateMove.Moved) flight.sendGate(now, GateState.Full, batch.pending)
                Flushed.Full
            }
            is SendFault.Datagram -> {
                heard(fault)
                if (fault.whose == Whose.AnEarlierOne && batch.offer() == Offer.First) {
                    batch.offerAgain()
                    return so
                }
                tally.refused(who, fault.refusal)
                if (goneFor(fault)) die(on, SocketFault.Closed)
                batch.took(1)
                so
            }
            is SendFault.Socket -> {
                // What was for the dead socket is dropped; a second socket's probes behind it still leave.
                die(on, fault.fault)
                batch.took(1)
                Flushed.Dead
            }
        }
    }

    private fun laneBack() = lastOut(gate.back())

    /** A lane came back or left its send: the last one out of a shut or cut socket finishes its close. */
    private fun lastOut(back: LaneBack) {
        when (back) {
            LaneBack.Returned -> Unit
            LaneBack.LoopCloses -> port.poke()
            LaneBack.ThisThreadCloses -> io.close()
        }
    }

    /** Loop thread: the carrying socket failed for good, as [fault] says, by another sign than a send or a receive. */
    fun failed(fault: SocketFault) = die(health.view(), fault)

    /** Loop thread: another socket carries from now on, whatever became of the one before. */
    fun replaced(ticket: SocketTicket) = health.replaced(ticket)

    private fun die(
        on: SocketHealth,
        fault: SocketFault,
    ) {
        if (health.died(on, fault) == Death.First) port.submit(died)
    }
}
