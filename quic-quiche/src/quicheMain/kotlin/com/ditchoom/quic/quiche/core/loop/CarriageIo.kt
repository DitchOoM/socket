package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.demux.Admitted
import com.ditchoom.quic.quiche.core.observe.FlightRing
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.TraceSection
import com.ditchoom.quic.quiche.core.observe.traced
import com.ditchoom.quic.quiche.core.ready.SocketRefs
import com.ditchoom.quic.quiche.core.sched.SendPort
import com.ditchoom.quic.quiche.core.sched.SocketHealth
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.quic.quiche.core.udp.closedQuietly

/** How a read of a second socket ended: drained or bounded, or the socket found closed. */
internal enum class BesideRead { Read, Closed }

/**
 * An endpoint's sockets as its two-socket [io] holds them: the carrying socket is the io's own and the one beside it is
 * the io's second. It reads them, and makes the changes a [Carriage]'s steps ask for; which socket carries is the
 * carriage's alone. A part of [Endpoint], loop thread only.
 */
@LoopOnly
internal class CarriageIo(
    private val io: DatagramBatchIo,
    private val refs: SocketRefs,
    private val readiness: Readiness,
) {
    /** Whether a socket may hold datagrams, [ReceiveInput.Backlog] when its io holds some the poller never signals. */
    private var carryingInput = ReceiveInput.Maybe
    private var besideInput = ReceiveInput.Maybe

    /** What the last [receiveCarrying] came to. */
    var lastRead = CarryingRead.Nothing
        private set

    /** Whether the last read of the second socket found nothing more. */
    fun besideDrained(): Boolean = besideInput == ReceiveInput.Drained

    /** The second socket may hold datagrams the poller has not reported yet: the next read looks, whatever the last one found. */
    fun besideMayHold() {
        if (besideInput != ReceiveInput.Backlog) besideInput = ReceiveInput.Maybe
    }

    fun readable(via: Via) {
        when (via) {
            Via.Carrying -> if (carryingInput != ReceiveInput.Backlog) carryingInput = ReceiveInput.Maybe
            Via.Probing -> if (besideInput != ReceiveInput.Backlog) besideInput = ReceiveInput.Maybe
        }
    }

    /** The carrying socket failed for good and is read no more: nothing it held back is waited for. */
    fun carryingLost() {
        carryingInput = ReceiveInput.Drained
    }

    /** Whether the io holds datagrams the poller will never signal on a socket [carriage] reads. */
    fun backlog(carriage: Carriage): Boolean =
        when (carriage) {
            is Carriage.Two, is Carriage.Draining -> carryingInput == ReceiveInput.Backlog || besideInput == ReceiveInput.Backlog
            is Carriage.One, is Carriage.Opening, is Carriage.Lent -> carryingInput == ReceiveInput.Backlog
            is Carriage.Unplaced, is Carriage.Dead, is Carriage.Left -> false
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
                is Carriage.One -> carriage.carrying.ticket
                is Carriage.Opening -> carriage.carrying.ticket
                is Carriage.Two -> carriage.carrying.ticket
                is Carriage.Draining -> carriage.carrying.ticket
                is Carriage.Lent -> SocketTicket.FIRST
                is Carriage.Unplaced, is Carriage.Dead, is Carriage.Left -> return
            }
        when (route) {
            is Route.Fixed -> readCarrying(on, route, batch, counts, clock, socket, reading, ring)
            is Route.Demux -> {
                route.demux.passBegins()
                readCarrying(on, route, batch, counts, clock, socket, reading, ring)
                while (budget.state() == Budget.Left && route.demux.admitSome(route.out.batch) == Admitted.More) {
                    carryingInput = ReceiveInput.Maybe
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
        if (carryingInput == ReceiveInput.Drained && readiness == Readiness.Polled) return
        var taken = 0
        var cut = 0
        while (taken + cut + batch.limits.maxDatagrams <= MAX_PER_PASS) {
            if (!repliesFit(route, batch, socket, ring, clock)) break
            val got = traced(TraceSection.ReceiveBatch) { io.receive(batch) }
            cut += batch.takeTruncated()
            when (got) {
                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog -> {
                    carryingInput = if (got is ReceiveBatchResult.GotWithBacklog) ReceiveInput.Backlog else ReceiveInput.Maybe
                    taken += batch.count
                    route.deliver(batch, clock.now(), on)
                }
                is ReceiveBatchResult.GotLast -> {
                    carryingInput = ReceiveInput.Drained
                    taken += batch.count
                    route.deliver(batch, clock.now(), on)
                    break
                }
                is ReceiveBatchResult.Nothing -> {
                    carryingInput = ReceiveInput.Drained
                    break
                }
                is ReceiveBatchResult.Failed -> {
                    route.deliver(batch, clock.now(), on)
                    carryingInput = ReceiveInput.Drained
                    val health = socket.receiveFailed(got.error)
                    if (got.error is UdpError.Unnamed && health is SocketHealth.Live) {
                        lastRead = if (taken > 0 || lastRead == CarryingRead.Took) CarryingRead.FailedAfterSome else CarryingRead.Failed
                    }
                    break
                }
            }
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

    /** Opens second socket [ticket] on [bind]'s address beside the carrying one, pinned as [pin] says. */
    fun openBeside(
        bind: PathKey,
        ticket: SocketTicket,
        pin: SocketPin,
    ): Beside = io.openBeside(bind, ticket, pin)

    /** Whether the second socket being made is ready. */
    fun settleBeside(): Beside = io.settleBeside()

    /**
     * Closes the second socket, open or being made. A close is often made as a socket fails; what it throws is the
     * second socket's alone, so it is dropped ([closedQuietly]).
     */
    fun closeBeside() = closedQuietly { io.closeSecond() }

    /** A second socket just opened is polled as [token], unless the poller refuses it. */
    fun seatBeside(
        poller: Poller,
        token: Int,
    ): PollerAnswer {
        besideInput = ReceiveInput.Maybe
        return poller.add(refs.second, token)
    }

    /** The second socket polled as [token] is closed and its slot given back. */
    fun dropBeside(
        poller: Poller,
        seats: Loop,
        token: Int,
    ) {
        unseatBeside(poller, seats, token)
        closeBeside()
    }

    /** The second socket's slot [token] is given back; the io's close closes the socket. */
    fun unseatBeside(
        poller: Poller,
        seats: Loop,
        token: Int,
    ) {
        poller.remove(token)
        seats.unseat(token)
    }

    /**
     * The second socket, polled as [beside], carries from now on, polled as [carrying]; the one it leaves is the io's
     * second now, read only, and polled as [beside] where [left] says it is read on. One that is not is never polled again: it may be
     * closed.
     */
    fun promote(
        poller: Poller,
        carrying: Int,
        beside: Int,
        left: LeftRead,
    ): TakenOver {
        poller.remove(carrying)
        poller.remove(beside)
        io.promote()
        val carries = poller.add(refs.carrying, carrying)
        val leaves =
            when (left) {
                is LeftRead.Kept -> poller.add(refs.second, beside)
                is LeftRead.None -> PollerAnswer.Taken
            }
        val leftInput = carryingInput
        carryingInput = if (besideInput == ReceiveInput.Backlog) ReceiveInput.Backlog else ReceiveInput.Maybe
        besideInput = if (leftInput == ReceiveInput.Backlog) ReceiveInput.Backlog else ReceiveInput.Maybe
        return TakenOver(carries, leaves)
    }

    /**
     * Reads what waits on second socket [ticket], up to [MAX_PER_PASS] datagrams, handing each read to [route]; what a
     * read that failed had taken is handed on too.
     */
    fun readBeside(
        ticket: SocketTicket,
        route: Route,
        batch: ReceiveBatch,
        counts: LoopCounts,
        clock: LoopClock,
    ): BesideRead {
        if (besideInput == ReceiveInput.Drained && readiness == Readiness.Polled) return BesideRead.Read
        var taken = 0
        var cut = 0
        var read = BesideRead.Read
        while (taken + cut + batch.limits.maxDatagrams <= MAX_PER_PASS) {
            val got = traced(TraceSection.ReceiveBatch) { io.receiveSecond(batch) }
            cut += batch.takeTruncated()
            when (got) {
                is ReceiveBatchResult.Got, is ReceiveBatchResult.GotWithBacklog -> {
                    besideInput = if (got is ReceiveBatchResult.GotWithBacklog) ReceiveInput.Backlog else ReceiveInput.Maybe
                    taken += batch.count
                    route.deliver(batch, clock.now(), ticket)
                }
                is ReceiveBatchResult.GotLast -> {
                    besideInput = ReceiveInput.Drained
                    taken += batch.count
                    route.deliver(batch, clock.now(), ticket)
                    break
                }
                is ReceiveBatchResult.Nothing -> {
                    besideInput = ReceiveInput.Drained
                    break
                }
                is ReceiveBatchResult.Failed -> {
                    taken += batch.count
                    route.deliver(batch, clock.now(), ticket)
                    besideInput = ReceiveInput.Drained
                    if (got.error is UdpError.SocketClosed) read = BesideRead.Closed
                    break
                }
            }
        }
        counts.received(taken)
        counts.truncated(cut)
        return read
    }
}

/**
 * Reads second socket [ticket] until a read finds it empty, handing each read to [route]: the last look at a left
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
    ticket: SocketTicket,
    route: Route,
    batch: ReceiveBatch,
    counts: LoopCounts,
    clock: LoopClock,
) {
    besideMayHold()
    var passes = 0
    while (passes++ < LAST_LOOK_PASSES && readBeside(ticket, route, batch, counts, clock) == BesideRead.Read && !besideDrained()) Unit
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
