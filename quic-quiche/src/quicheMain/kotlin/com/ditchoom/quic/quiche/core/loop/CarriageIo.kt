package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.quic.quiche.core.demux.Admitted
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.TraceSection
import com.ditchoom.quic.quiche.core.observe.traced
import com.ditchoom.quic.quiche.core.sched.ReadFault
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.ReadRoom
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.closedQuietly

/** How a read of a socket beside the carrying one ended: drained or bounded, or the socket found closed. */
internal enum class BesideRead { Read, Closed }

/**
 * An endpoint's sockets as its [io] holds them, each by its ticket. It reads them, and makes the changes a [Carriage]'s steps ask for;
 * which socket carries is the carriage's alone. A part of [Endpoint], loop thread only.
 */
@LoopOnly
internal class CarriageIo(
    private val io: EndpointLinks,
    private val refs: SocketRefs,
    private val readiness: Readiness,
) {
    /** What the carrying socket may hold. */
    private val carryingInput = SocketInput()

    /** What the last [receiveCarrying] came to. */
    var lastRead = CarryingRead.Nothing
        private set

    /** The carrying socket may hold datagrams. */
    fun carryingReadable() = carryingInput.mayHold()

    /** Whether it may: what it does not hold for certain, it is asked for. */
    fun mayHold(): Boolean = carryingInput.now != ReceiveInput.Drained || readiness != Readiness.Polled

    /** The carrying socket failed for good and is read no more: nothing it held back is waited for. */
    fun carryingLost() {
        carryingInput.read(ReceiveInput.Drained)
    }

    /** Whether the io holds datagrams the poller will never signal on a socket [carriage] reads. */
    fun backlog(carriage: Carriage): Boolean =
        when (carriage) {
            is Carriage.Several -> carryingInput.now == ReceiveInput.Backlog || carriage.besideHolds()
            is Carriage.One, is Carriage.Lent -> carryingInput.now == ReceiveInput.Backlog
            is Carriage.Unplaced, is Carriage.Dead, is Carriage.Left -> false
        }

    /** Whether a socket beside the carrying one holds some. Asked each pass: it allocates nothing. */
    private fun Carriage.Several.besideHolds(): Boolean {
        for (i in beside.indices) {
            val one = beside[i]
            if (one is BesideSocket.Polled && one.input.now == ReceiveInput.Backlog) return true
        }
        return false
    }

    /**
     * Receives what waits on the carrying socket [carriage] names and hands it to [route]. A server then starts
     * held handshakes a chunk at a time while [budget] lasts, reading the socket again after each chunk so its buffer
     * never fills while they start; reading is never cut by the budget, so nothing waits in the kernel to be read stale.
     * A socket that rests ([reading]) is not read; the held handshakes start all the same.
     */
    fun receiveCarrying(
        carriage: Carriage,
        route: Route,
        socket: SendPort,
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
        budget: ReceiveBudget,
        reading: Reading,
        ring: FlightRing,
    ) {
        lastRead = CarryingRead.Nothing
        val on =
            when (carriage) {
                is Carriage.Owned -> carriage.carrying.ticket
                is Carriage.Lent -> SocketTicket.FIRST
                is Carriage.Unplaced, is Carriage.Dead, is Carriage.Left -> return
            }
        when (route) {
            is Route.Fixed -> readCarrying(on, route, batch, counts, clock, socket, reading, ring)
            is Route.Demux -> {
                route.demux.passBegins()
                readCarrying(on, route, batch, counts, clock, socket, reading, ring)
                while (budget.state() == Budget.Left && route.demux.admitSome(route.out.batch) == Admitted.More) {
                    carryingInput.read(ReceiveInput.Maybe)
                    readCarrying(on, route, batch, counts, clock, socket, reading, ring)
                }
            }
        }
    }

    /**
     * Reads the carrying socket [on] names until drained or a batch more could pass [MAX_PER_PASS], handing each read to
     * [route]; a read's datagrams reach quiche at one [clock] reading. A failed read is told to [socket].
     */
    private fun readCarrying(
        on: SocketTicket,
        route: Route,
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
        socket: SendPort,
        reading: Reading,
        ring: FlightRing,
    ) {
        if (reading == Reading.Resting || lastRead.failed()) return
        if (!mayHold()) return
        var taken = 0
        var cut = 0
        var answers = 0
        while (taken + cut + answers + batch.limits.maxDatagrams <= MAX_PER_PASS) {
            if (!repliesFit(route, batch, socket, ring, clock)) break
            val got = traced(TraceSection.ReceiveBatch) { io.receive(on, batch) }
            cut += batch.takeTruncated()
            taken += batch.count
            carryingInput.read(inputAfter(got, batch))
            if (batch.room() != ReadRoom.Untouched) route.deliver(batch, clock.now(), on)
            when (got) {
                is ReceiveResult.Refused -> {
                    if (socket.receiveFailed(got.refusal) == ReadFault.Unnamed) {
                        lastRead = if (taken > 0 || lastRead == CarryingRead.Took) CarryingRead.FailedAfterSome else CarryingRead.Failed
                    }
                }
                // A closed port is a hint for whoever dials it (the address race of a connect); it ends nothing. No route is for the timers.
                is ReceiveResult.PeerRefused -> {
                    answers++
                    if (got.why == DatagramRefusal.PeerRefusal.Unreachable.Port) socket.receiveFailed(got.why)
                }
                is ReceiveResult.Got, is ReceiveResult.Backlog, is ReceiveResult.Empty -> Unit
            }
            if (carryingInput.now == ReceiveInput.Drained) break
        }
        if (taken > 0 && !lastRead.failed()) lastRead = CarryingRead.Took
        counts.received(taken)
        counts.truncated(cut)
    }

    /**
     * Whether the stateless answers to one more read fit a server's send batch. A read of up to a batch of Initials can each
     * owe a Retry, and the batch only goes out at the end of the pass: when the next read could overfill it, it goes out here,
     * in order, ahead of anything a connection writes later. A socket that does not take it stops the reading for this pass,
     * leaving what it holds in the kernel's buffer: no reply is dropped for room, and the pass stays bounded.
     */
    private fun repliesFit(
        route: Route,
        batch: ReceiveBatch,
        socket: SendPort,
        ring: FlightRing,
        clock: LoopClock,
    ): Boolean {
        val out =
            when (route) {
                is Route.Demux -> route.out.batch
                is Route.Fixed -> return true
            }
        if (out.takesAnswersTo(batch.limits)) return true
        traced(TraceSection.SendBatch) { socket.flush(out, ring, clock.now()) }
        return out.takesAnswersTo(batch.limits)
    }

    /** Whether the carrying socket is still open. */
    fun probe(): SocketProbe = io.probe()

    /** Opens socket [ticket] on [bind]'s address beside the carrying one, pinned as [pin] says. */
    fun open(
        bind: PeerKey,
        ticket: SocketTicket,
        pin: SocketPin,
    ): Beside = io.open(ticket, bind, pin)

    /** Whether socket [ticket], being made, is ready. */
    fun settle(ticket: SocketTicket): Beside = io.settle(ticket)

    /** [socket], just opened, is polled, unless the poller refuses it. */
    fun watch(
        poller: Poller,
        socket: BesideSocket.Polled,
    ): PollerAnswer = poller.add(refs.of(socket.held.ticket), socket.token)

    /**
     * [socket] is closed, and its slot given back. A close is often made as a socket fails; what it throws is that
     * socket's alone, so it is dropped ([closedQuietly]).
     */
    fun drop(
        poller: Poller,
        seats: Loop,
        socket: BesideSocket,
    ) {
        unseat(poller, seats, socket)
        closedQuietly { io.close(socket.held.ticket) }
    }

    /** [socket]'s slot is given back, if it is open; the io's close closes the socket. */
    fun unseat(
        poller: Poller,
        seats: Loop,
        socket: BesideSocket,
    ) {
        when (socket) {
            is BesideSocket.Making -> Unit
            is BesideSocket.Polled -> {
                poller.remove(socket.token)
                seats.unseat(socket.token)
            }
        }
    }

    /**
     * [to] carries from now on, polled as [carrying]; the one it leaves, [from], is polled in [to]'s
     * place where [left] says it is read on, and written no more unless its path stays open. One that is not is never polled again: it may be closed.
     */
    fun promote(
        poller: Poller,
        carrying: Int,
        from: BesideSocket.Polled,
        to: BesideSocket.Open,
        left: LeftRead,
    ): TakenOver {
        poller.remove(carrying)
        poller.remove(to.token)
        io.carry(
            to.held.ticket,
            when (left) {
                is LeftRead.Spare -> LeftWrites.BestEffort
                is LeftRead.Kept, is LeftRead.None -> LeftWrites.Never
            },
        )
        val carries = poller.add(refs.carrying, carrying)
        val leaves =
            when (left) {
                is LeftRead.Kept, is LeftRead.Spare -> watch(poller, from)
                is LeftRead.None -> PollerAnswer.Taken
            }
        from.input.follows(carryingInput)
        carryingInput.follows(to.input)
        return TakenOver(carries, from.held.ticket, leaves)
    }

    /**
     * Reads what waits on [socket], up to [MAX_PER_PASS] datagrams, handing each read to [route]; what a
     * read that failed had taken is handed on too.
     */
    fun readBeside(
        socket: BesideSocket.Polled,
        route: Route,
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
    ): BesideRead {
        val input = socket.input
        if (input.now == ReceiveInput.Drained && readiness == Readiness.Polled) return BesideRead.Read
        val ticket = socket.held.ticket
        var taken = 0
        var cut = 0
        var answers = 0
        var read = BesideRead.Read
        while (taken + cut + answers + batch.limits.maxDatagrams <= MAX_PER_PASS) {
            val got = traced(TraceSection.ReceiveBatch) { io.receive(ticket, batch) }
            cut += batch.takeTruncated()
            taken += batch.count
            input.read(inputAfter(got, batch))
            if (batch.room() != ReadRoom.Untouched) route.deliver(batch, clock.now(), ticket)
            if (got is ReceiveResult.PeerRefused) answers++
            if (got is ReceiveResult.Refused && got.refusal is DatagramRefusal.LinkRefusal.Closed) read = BesideRead.Closed
            if (input.now == ReceiveInput.Drained) break
        }
        counts.received(taken)
        counts.truncated(cut)
        return read
    }
}

/** What a socket may still hold after a read that filled [batch] and answered [got]. */
private fun inputAfter(
    got: ReceiveResult,
    batch: ReceiveBatch,
): ReceiveInput =
    when (got) {
        is ReceiveResult.Refused, is ReceiveResult.Empty -> ReceiveInput.Drained
        // An answer to a datagram sent before came in the place of what waits behind it. Each counts as a datagram read, so a pass ends.
        is ReceiveResult.PeerRefused -> ReceiveInput.Maybe
        // Whole messages the link holds back wait where the poller cannot see them: read again before sleeping.
        is ReceiveResult.Backlog -> if (batch.room() == ReadRoom.Untouched) ReceiveInput.Drained else ReceiveInput.Backlog
        // A read that stopped short of the room it had found the socket empty (the poller is level-triggered: what came after it signals).
        is ReceiveResult.Got -> if (batch.room() == ReadRoom.Used) ReceiveInput.Maybe else ReceiveInput.Drained
    }

/**
 * Reads [socket] until a read finds it empty, handing each read to [route]: the last look at a left
 * socket before it is closed, so a datagram already in its receive buffer is not lost to a loop that was held up. A
 * socket found closed has nothing more to give.
 *
 * It stops after [LAST_LOOK_PASSES] reads of [MAX_PER_PASS] datagrams even if the socket still gives, so a sender that
 * refills it as fast as it is read (a spoofed or hostile source address) cannot hold this loop. The number is what the
 * receive buffer could have held when the look began, not a clock: the library asks for a receive buffer of a few MiB,
 * and [LAST_LOOK_PASSES] * [MAX_PER_PASS] = 4096 datagrams is 4 MiB of 1 KiB ones, more than the smallest datagrams the
 * kernel counts against that size let it hold. What arrives after the look began is not what it is for.
 */
internal fun CarriageIo.readBesideEmpty(
    socket: BesideSocket.Left,
    route: Route,
    batch: ReceiveBatch,
    counts: LoopCounts,
    clock: LoopClock,
) {
    val input = socket.input
    input.mayHold()
    var passes = 0
    while (passes++ < LAST_LOOK_PASSES && input.now != ReceiveInput.Drained) {
        if (readBeside(socket, route, batch, counts, clock) == BesideRead.Closed) return
    }
}

/** How many reads of [MAX_PER_PASS] datagrams the last look at a left socket makes at most: see [readBesideEmpty]. */
internal const val LAST_LOOK_PASSES = 32

/**
 * Per socket and pass, so a flood starves no deadline and, as much, so the ACKs for what a pass read go out at least every
 * this many datagrams: a sender is ACK-clocked, and a pass that reads a burst as it arrives (a macOS loop against a
 * 2.5 GbE Linux sender) held its one ACK until the burst ended. Two batches: measured 50 MiB/s at 512 and 190 MiB/s at 64
 * or 128 for that pair, the same on loopback and on Linux; docs/perf-log.md.
 */
internal const val MAX_PER_PASS = 128
