package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.DropReason
import com.ditchoom.quic.quiche.QuicheSendInfo
import com.ditchoom.quic.quiche.core.life.CloseDatagram
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.path.CONNECTED_PEER
import com.ditchoom.quic.quiche.core.path.Outgoing
import com.ditchoom.quic.quiche.core.path.Sorting
import com.ditchoom.quic.quiche.core.path.Window
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.Room
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** What became of the last datagram quiche wrote: none was written, it is in the batch, or no socket of ours took it. */
internal enum class LastOut { None, Kept, Dropped }

/** Whether quiche has written any datagram of the connection yet: once it has, what it carried may be on the wire. */
internal enum class FirstOut { NotYet, Written }

/** Whether quiche was asked for what its last timer made it owe on the path that carries. */
internal enum class TimerOutput { Asked, Owed }

/**
 * Datagrams out: the only file that asks quiche for output and reads its send infos. Each datagram goes where the
 * connection's [Paths] say: all to one target, or each by the address quiche wrote it for; one for a path no socket of
 * ours holds is dropped and recorded ([DropWhy.NoSocketForPath]). Remembers what became of the last datagram of its
 * last write: the write that makes quiche drain ends with its CONNECTION_CLOSE. Each datagram is recorded at the time
 * quiche wrote it, which its round trips and probes are measured from and which a replay sends it at ([writtenAt]).
 * A write's datagrams leave together, in one batch.
 */
@Confined
internal class Egress(
    private val q: QuicheConnRef,
    private val counts: ConnCounts,
    private val clock: LoopClock,
) {
    private var last = LastOut.None
    private var lastOffset = 0
    private var lastLength = 0
    private var lastTo = CONNECTED_PEER

    /** The datagram the write kept before its last, which a close before confirmation writes its Handshake packet in. */
    private var before = LastOut.None
    private var beforeOffset = 0
    private var beforeLength = 0
    private var beforeTo = CONNECTED_PEER
    private var first = FirstOut.NotYet
    private var mismatchOffset = 0L
    private val feed = EgressFeed()
    private var refusedCode = 0

    /** When quiche wants the last datagram it wrote on the wire, on the loop's clock. */
    private var lastDeparts = DepartsAt(0L)

    /** The latest the loop's clock is known to have reached when the last datagram was written: its write's start, or later. */
    private var lastReadNanos = 0L
    private var timerOutput = TimerOutput.Asked

    /** Why a write ended as [Wrote.ClockMismatch]: libquiche paces on another clock, [mismatchOffset] apart. */
    fun mismatch(): PacingClockMismatch = PacingClockMismatch(mismatchOffset)

    /** What quiche refused a queued datagram with, once a write ended as [Wrote.DatagramRefused]. */
    fun datagramRefusal(): DatagramRefusedByQuiche = DatagramRefusedByQuiche(feed.refusedCode)

    /** What quiche refused the last write with, once it ended as [Wrote.Refused]. */
    fun refusal(): QuicheSendRefused = QuicheSendRefused(refusedCode)

    /** quiche's timer ran: what it makes quiche owe is written by the next write that asks for everything. */
    fun timerRan() {
        timerOutput = TimerOutput.Owed
    }

    fun timerOutput(): TimerOutput = timerOutput

    /** Whether quiche has written any datagram of this connection, kept or dropped. */
    fun firstOut(): FirstOut = first

    /** What became of the last datagram quiche wrote in the last write. */
    fun last(): LastOut = last

    /** The size of the datagram the last write left, for the close's fact. */
    fun lastSize(): Int = lastLength

    /**
     * The datagrams of the close the last write ended with, while [last] is [LastOut.Kept]: its last, and before the
     * handshake is [confirmation], the long-header datagram before a 1-RTT last, which carries the Handshake packet's copy.
     */
    fun closeDatagrams(
        out: SendBatch,
        confirmation: Confirmation,
    ): List<CloseDatagram> {
        val final = CloseDatagram(lastOffset, lastLength, lastTo.target, lastTo.socket)
        val split =
            when (confirmation) {
                Confirmation.Pending ->
                    before == LastOut.Kept && longHeader(out, beforeOffset) && !longHeader(out, lastOffset)
                Confirmation.Confirmed -> false
            }
        return if (split) listOf(CloseDatagram(beforeOffset, beforeLength, beforeTo.target, beforeTo.socket), final) else listOf(final)
    }

    private fun longHeader(
        out: SendBatch,
        offset: Int,
    ): Boolean = out.storage.byteAt(offset) and LONG_HEADER != 0

    /** Writes quiche's output into [out] at once; each time it runs dry with its queue emptied, [datagrams] queued to send refill it. */
    fun write(
        out: SendBatch,
        paths: Paths,
        flight: ConnFlight,
        datagrams: Datagrams,
    ): Wrote {
        last = LastOut.None
        before = LastOut.None
        val at = clock.now()
        timerOutput = TimerOutput.Asked
        if (feed.fed(datagrams, at) == Dry.Refused) return flight.passed(Wrote.DatagramRefused)
        while (out.room() == Room.Open) {
            one(out, paths, flight, at).fold(
                done = {
                    when (feed.ranDry(datagrams, at)) {
                        Dry.No -> counts.datagramsRefilledAfterDry()
                        Dry.Yes -> return flight.passed(Wrote.All)
                        Dry.Refused -> return flight.passed(Wrote.DatagramRefused)
                    }
                },
                wrote = { datagrams.quicheWrote() },
                refused = { return flight.passed(refused(it)) },
            )
        }
        return flight.passed(Wrote.BatchFull)
    }

    private fun refused(code: Int): Wrote {
        refusedCode = code
        return Wrote.Refused
    }

    /**
     * Writes quiche's output into [out] at the pace [pacer] holds it to. Each datagram is judged at [lastReadNanos], not at
     * the write's start: where quiche reads its own clock, a thread stalled inside the write gets a stamp of now that lies
     * past the allowance from the start, and that is no pacing. The connection's first datagram judges the clocks first; a
     * connection on another clock that does not end is written unpaced.
     */
    fun writePaced(
        out: SendBatch,
        paths: Paths,
        pacer: Pacer,
        flight: ConnFlight,
        datagrams: Datagrams,
    ): Wrote {
        last = LastOut.None
        before = LastOut.None
        val at = clock.now()
        if (feed.fed(datagrams, at) == Dry.Refused) return flight.passed(Wrote.DatagramRefused)
        if (pacer.state(at) == PaceState.Holding) return flight.passed(Wrote.Paced)
        timerOutput = TimerOutput.Asked
        while (out.room() == Room.Open) {
            one(out, paths, flight, at).fold(
                done = {
                    when (feed.ranDry(datagrams, at)) {
                        Dry.No -> counts.datagramsRefilledAfterDry()
                        Dry.Yes -> return flight.passed(Wrote.All)
                        Dry.Refused -> return flight.passed(Wrote.DatagramRefused)
                    }
                },
                wrote = { datagrams.quicheWrote() },
                refused = { return flight.passed(refused(it)) },
            )
            when (judged(pacer, at, flight)) {
                is ClockVerdict.Differs ->
                    when (pacer.response()) {
                        is MismatchResponse.Unpaced -> Unit
                        is MismatchResponse.Fail -> return flight.passed(Wrote.ClockMismatch)
                    }
                is ClockVerdict.Unjudged, is ClockVerdict.Pinned, is ClockVerdict.Agrees ->
                    when (pacer.sent(lastDeparts, Nanos(lastReadNanos))) {
                        is Due.Now -> Unit
                        is Due.Hold -> return flight.passed(Wrote.Paced)
                    }
            }
        }
        return flight.passed(Wrote.BatchFull)
    }

    /**
     * While the socket [full] has no room: writes into [out] what quiche owes from the client's other ends, one end after the other, and asks it for
     * nothing else. As [pacing] holds the connection's other writes.
     */
    fun writeBeside(
        out: SendBatch,
        paths: Paths.Client,
        full: SocketTicket,
        flight: ConnFlight,
        pacing: Pacing,
    ): Wrote {
        last = LastOut.None
        before = LastOut.None
        val at = clock.now()
        paths.paths.eachEndBeside(full) { local ->
            while (true) {
                if (out.room() == Room.Full) return flight.passed(Wrote.BatchFull)
                val offset = out.nextOffset()
                val info = paths.sendInfo()
                val window = paths.window(Window(out.limits.maxDatagramSize))
                val asked = q.api.connSendFrom(q.handle, out.storage.address + offset, window.bytes, local.address, local.length, info)
                DatagramStep(asked).fold(
                    done = { return@eachEndBeside },
                    wrote = { wrote(out, paths, info, offset, it, flight, at) },
                    refused = { return flight.passed(refused(it)) },
                )
                if (holds(pacing)) return flight.passed(Wrote.SocketFull)
            }
        }
        return flight.passed(Wrote.SocketFull)
    }

    /** Whether quiche wants nothing more on the wire yet after the datagram just written; on another clock its word is not taken. */
    private fun holds(pacing: Pacing): Boolean =
        when (pacing) {
            is Pacing.Unpaced -> false
            is Pacing.ByQuiche ->
                pacing.pacer.verdict() !is ClockVerdict.Differs && pacing.pacer.sent(lastDeparts, Nanos(lastReadNanos)) is Due.Hold
        }

    /**
     * The connection's clock verdict, judged by the datagram just written when it is the first; the write began at [at]
     * and the clock is read again now, so the readings bracket quiche's. A mismatch is counted and recorded then, once.
     */
    private fun judged(
        pacer: Pacer,
        at: Nanos,
        flight: ConnFlight,
    ): ClockVerdict =
        when (val v = pacer.verdict()) {
            is ClockVerdict.Unjudged ->
                when (val judged = pacer.judge(lastDeparts, at, clock.now())) {
                    is ClockVerdict.Differs -> judged.also { mismatched(it, at, flight) }
                    is ClockVerdict.Unjudged, is ClockVerdict.Pinned, is ClockVerdict.Agrees -> judged
                }
            is ClockVerdict.Pinned, is ClockVerdict.Agrees, is ClockVerdict.Differs -> v
        }

    private fun mismatched(
        verdict: ClockVerdict.Differs,
        at: Nanos,
        flight: ConnFlight,
    ) {
        counts.pacingClockMismatch()
        flight.pacingClockMismatch(at, verdict.offsetNanos)
        mismatchOffset = verdict.offsetNanos
    }

    private fun one(
        out: SendBatch,
        paths: Paths,
        flight: ConnFlight,
        at: Nanos,
    ): DatagramStep {
        val offset = out.nextOffset()
        val info = paths.sendInfo()
        val window = paths.window(Window(out.limits.maxDatagramSize))
        val step = DatagramStep(q.api.connSend(q.handle, out.storage.address + offset, window.bytes, info))
        step.fold(done = { }, wrote = { wrote(out, paths, info, offset, it, flight, at) }, refused = { })
        return step
    }

    /** quiche wrote a datagram of [written] bytes at [offset], and told [info] of it: it goes where [paths] say. */
    private fun wrote(
        out: SendBatch,
        paths: Paths,
        info: QuicheSendInfo,
        offset: Int,
        written: Int,
        flight: ConnFlight,
        at: Nanos,
    ) {
        first = FirstOut.Written
        before = last
        beforeOffset = lastOffset
        beforeLength = lastLength
        beforeTo = lastTo
        lastOffset = offset
        lastLength = written
        lastDeparts = DepartsAt(q.api.sendInfoAtNanos(info))
        val sent = writtenAt(at, flight.clockReads)
        when (val sorting = paths.sorting()) {
            is Sorting.Fixed -> kept(out, sorting.to, sent, flight)
            is Sorting.ByAddress -> {
                // The address that names the datagram's path: a client's own, the peer's for a server.
                val address =
                    when (paths) {
                        is Paths.Client -> q.api.sendInfoFromAddr(info)
                        is Paths.Server -> q.api.sendInfoToAddr(info)
                    }
                when (val to = paths.outgoing(address)) {
                    is Outgoing.To -> kept(out, to, sent, flight)
                    is Outgoing.Dropped -> dropped(address, sent, flight)
                }
            }
        }
    }

    /**
     * When quiche wrote the datagram it just wrote: its own clock read, which its send info tells unless its pacer wants the datagram
     * later ([DepartsAt]); never before the write's start [from], which is early by every call made before quiche read its clock, a cold
     * one's by milliseconds. A departure past [from] is therefore the clock's or the pacer's, and only the clock says which: the
     * datagram was written no later than now. For a traced connection it is always asked, as a replay runs quiche at the recorded time;
     * another one's only past [UNREAD_AHEAD], so its flight may hold a departure for the write, that much later at most.
     */
    private fun writtenAt(
        from: Nanos,
        reads: ClockReads,
    ): Nanos {
        lastReadNanos = from.value
        val ahead = lastDeparts.after(from)
        if (ahead <= 0L) return from
        if (ahead <= UNREAD_AHEAD && reads == ClockReads.Few) return Nanos(lastDeparts.nanos)
        lastReadNanos = maxOf(from.value, clock.now().value)
        return Nanos(minOf(lastDeparts.nanos, lastReadNanos))
    }

    private fun kept(
        out: SendBatch,
        to: Outgoing.To,
        at: Nanos,
        flight: ConnFlight,
    ) {
        last = LastOut.Kept
        lastTo = to
        out.commit(lastLength, at.value, to.target, to.socket)
        flight.datagramOut(at, out.storage, lastOffset, lastLength)
    }

    /** The datagram is for a path no socket of ours holds: it is counted, and recorded with the address naming that path. */
    private fun dropped(
        address: Long,
        at: Nanos,
        flight: ConnFlight,
    ) {
        last = LastOut.Dropped
        counts.datagramDropped(DropReason.NoSocketForPath)
        val api = q.api
        val family = api.sockAddrFamily(address)
        val port = api.sockAddrPort(address)
        val hi = if (family == V4) 0L else api.sockAddrV6Hi(address)
        val lo = if (family == V4) api.sockAddrV4(address) else api.sockAddrV6Lo(address)
        flight.dropped(at, DropWhy.NoSocketForPath, lastLength, family, port, hi, lo)
    }

    /**
     * The last datagram, which no socket of ours held, goes as [to] says after all: it is still where it was written,
     * the batch's next slot, since nothing came after it.
     */
    fun sendDroppedTo(
        out: SendBatch,
        to: Outgoing.To,
        flight: ConnFlight,
    ) {
        last = LastOut.Kept
        lastTo = to
        val at = clock.now()
        out.commit(lastLength, at.value, to.target, to.socket)
        flight.datagramOut(at, out.storage, lastOffset, lastLength)
    }
}

/** How far past a write's start a departure may be, a warm call's lag, before an untraced connection reads the clock to bound it. */
private const val UNREAD_AHEAD = 250_000L

/** `AF_INET`'s family as the sockaddr readers report it. */
private const val V4 = 4

/** The header form bit of a QUIC packet's first byte: set in a long header (RFC 9000 §17.2). */
private const val LONG_HEADER = 0x80
