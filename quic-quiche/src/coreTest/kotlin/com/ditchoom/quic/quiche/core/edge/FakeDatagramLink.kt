package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.testing.OrderedQueue
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.testkit.fault.FaultScheduleBuilder
import com.ditchoom.testkit.fault.ImpairmentEngine
import com.ditchoom.testkit.fault.UnitDecision
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

/**
 * The one hostile network the shared QUIC tests run over: two ends joined by a link on a caller's virtual clock, which
 * every test target compiles and runs the same. It decides only what the network does to a datagram that an end's io
 * handed it; the io fakes ([VirtualPair]'s sockets, a test's own) keep what a socket does.
 *
 * What a link does to a datagram is the testkit's one fault vocabulary, [FaultSchedule], interpreted by an
 * [ImpairmentEngine] for each direction on its own (the datagrams travelling toward an end): delay and jitter, loss (also in
 * bursts), duplication, reordering, corruption, a blackhole. Units are numbered from 0 in send order per direction, from the
 * schedule's installation; every draw comes from the schedule's seed, so a seed and a script replay to the same fates. What
 * the vocabulary does not hold, being state of the link and not a fault, stays here:
 * - **propagation**: [oneWay] each way, which a test may change mid-flow;
 * - **MTU**: the largest datagram it carries ([mtu]); a larger one is lost, as DF makes it, and a test may change it mid-flow;
 * - **rate**: how many bytes a second it carries toward an end, behind an endless queue ([bytesPerSecond]);
 * - **now**: [dropNext] loses the next datagrams an end sends, [loseInFlight] everything in flight;
 * - **rebinding**: a NAT that gives an end's datagrams another source from now on ([rebind]);
 * - **holding**: what an end sends is kept at the link until [release] (arrives together) or [takeHeld].
 *
 * Tests never read the connection ids or tokens, which the production entropy owns. The link counts what it did ([counts]).
 */
internal class FakeDatagramLink(
    /** Virtual nanoseconds now: the clock the link's arrivals are stamped on. */
    private val now: () -> Long,
    private val seed: Long = 1L,
) {
    private val engines =
        mutableMapOf(
            End.Client to ImpairmentEngine(FaultSchedule.CLEAN),
            End.Server to ImpairmentEngine(FaultSchedule.CLEAN),
        )

    /** The schedule of what travels toward each end; a direction with none is clean. */
    private val schedules = mutableMapOf(End.Client to FaultSchedule.CLEAN, End.Server to FaultSchedule.CLEAN)

    /** What the engine decided for the datagram [admit] last carried toward each end, which [carry] enacts. */
    private val decided = mutableMapOf<End, UnitDecision?>(End.Client to null, End.Server to null)

    /** The schedule now in force toward [end]. */
    fun schedule(toward: End): FaultSchedule = schedules.getValue(toward)

    /**
     * What travels toward [toward] meets [schedule] from now on: its units are numbered from 0 again, from the next datagram
     * sent.
     */
    fun impair(
        toward: End,
        schedule: FaultSchedule,
    ) {
        schedules[toward] = schedule
        engines[toward] = ImpairmentEngine(schedule)
    }

    /**
     * What travels toward [toward] meets what [build] says, drawn from the link's seed (the other direction's draws from
     * the seed plus one, so two ends never see the same draws).
     */
    fun impair(
        toward: End,
        build: FaultScheduleBuilder.() -> Unit,
    ) = impair(toward, FaultSchedule(seed = if (toward == End.Server) seed else seed + 1, build))

    /** [impair] for each end, with what [build] says. */
    fun both(build: FaultScheduleBuilder.() -> Unit) {
        impair(End.Server, build)
        impair(End.Client, build)
    }

    /** The delay of what travels toward [end]: the link's propagation, which a test may change and datagrams sent after take. */
    private val propagation = mutableMapOf(End.Client to ZERO, End.Server to ZERO)

    /** The propagation toward [toward]. */
    fun oneWay(toward: End): Duration = propagation.getValue(toward)

    /** Sets the propagation toward [toward]. */
    fun oneWay(
        toward: End,
        delay: Duration,
    ) {
        propagation[toward] = delay
    }

    /** The delay both ways: a test may change it, and datagrams sent after take the new one. */
    var oneWay: Duration
        get() = propagation.getValue(End.Server)
        set(value) {
            propagation[End.Server] = value
            propagation[End.Client] = value
        }

    private val rates = mutableMapOf(End.Client to Long.MAX_VALUE, End.Server to Long.MAX_VALUE)

    /** When the link has carried everything sent toward each end so far. */
    private val lineFree = mutableMapOf(End.Client to Long.MIN_VALUE, End.Server to Long.MIN_VALUE)

    /** From now on the link carries [bytes] a second toward [toward], one datagram after the other, and loses none of what waits. */
    fun bytesPerSecond(
        toward: End,
        bytes: Long,
    ) {
        rates[toward] = bytes
    }

    /** When a datagram of [size] bytes sent now toward [to] has left the sender's end of the line. */
    private fun offTheLine(
        to: End,
        size: Int,
    ): Long {
        val rate = rates.getValue(to)
        if (rate == Long.MAX_VALUE) return now()
        val free = maxOf(now(), lineFree.getValue(to)) + size * NANOS_PER_SECOND / rate
        lineFree[to] = free
        return free
    }

    /** The largest datagram the link carries, its MTU less the headers; a larger one is sent and lost, as DF makes it. */
    var mtu: Int = Int.MAX_VALUE

    private val dropNextLeft = mutableMapOf(End.Client to 0, End.Server to 0)

    /** The next [count] datagrams sent by [from] are lost. */
    fun dropNext(
        from: End,
        count: Int,
    ) {
        dropNextLeft[other(from)] = count
    }

    private val rebinds = HashMap<End, PathKey>()

    /** A NAT rebinding: what [from] sends arrives from [source] from now on, until [unbind]. */
    fun rebind(
        from: End,
        source: PathKey,
    ) {
        rebinds[from] = source
    }

    fun unbind(from: End) {
        rebinds.remove(from)
    }

    /** One datagram on the link. */
    class Wired(
        val arrives: Long,
        val order: Long,
        val to: End,
        val bytes: ByteArray,
        /** The client port it is addressed to, or, toward the server, the client port it was sent from. */
        val port: Int,
        /** The address of the socket that sent it, whichever socket carries the connection when it arrives. */
        val source: PathKey,
    )

    /** What the link did, in datagrams, since it began. */
    class Counts {
        var sent = 0L
            internal set
        var delivered = 0L
            internal set
        var lost = 0L
            internal set
        var lostToMtu = 0L
            internal set
        var duplicated = 0L
            internal set

        /** Datagrams that arrive before one the link carried earlier toward the same end. */
        var reordered = 0L
            internal set

        /** Datagrams the schedule corrupted, each copy once. */
        var corrupted = 0L
            internal set
    }

    val counts = Counts()
    private val inFlight = OrderedQueue<Wired>(compareBy<Wired>({ it.arrives }, { it.order }))
    private var order = 0L

    private val held = mapOf(End.Client to ArrayList<Wired>(), End.Server to ArrayList())
    private val holding = HashSet<End>()

    /**
     * Whether the link carries a [size]-byte datagram [from] sent: the MTU, the next-to-lose count, then the schedule's
     * decision, which counts it as a unit even when the MTU lost it, so units are numbered in send order. A datagram not
     * admitted is lost.
     */
    fun admit(
        from: End,
        size: Int,
    ): Boolean {
        val toward = other(from)
        counts.sent++
        val decision = engines.getValue(toward).decide()
        decided[toward] = decision
        if (size > mtu) {
            counts.lostToMtu++
            counts.lost++
            return false
        }
        val scripted = dropNextLeft.getValue(toward) > 0
        if (scripted) dropNextLeft[toward] = dropNextLeft.getValue(toward) - 1
        if (scripted || decision is UnitDecision.Dropped) {
            counts.lost++
            return false
        }
        return true
    }

    /**
     * Puts a datagram [from] sent, which [admit] carried, on the link toward the other end, as the schedule decided:
     * delayed after the propagation and [extra], perhaps twice, perhaps with a byte changed (each copy its own). A held end keeps it
     * until [release].
     */
    fun carry(
        from: End,
        bytes: ByteArray,
        port: Int,
        source: PathKey,
        extra: Duration = ZERO,
    ) {
        val to = other(from)
        val delivered = decided.getValue(to) as UnitDecision.Delivered
        decided[to] = null
        val seen = rebinds[from] ?: source
        if (delivered.copies.size > 1) counts.duplicated++
        for (copy in delivered.copies) {
            val arrives =
                offTheLine(to, bytes.size) + propagation.getValue(to).inWholeNanoseconds + (copy.afterDelay + extra).inWholeNanoseconds
            if (arrives < latest.getValue(to)) counts.reordered++ else latest[to] = arrives
            val carried =
                if (copy.edits.none { it.offset < bytes.size }) {
                    bytes
                } else {
                    counts.corrupted++
                    bytes.copyOf().also { edited ->
                        for (edit in copy.edits) {
                            if (edit.offset <
                                edited.size
                            ) {
                                edited[edit.offset] = (edited[edit.offset].toInt() xor edit.flipMask).toByte()
                            }
                        }
                    }
                }
            val datagram = Wired(arrives, order++, to, carried, port, seen)
            if (from in holding) held.getValue(from).add(datagram) else inFlight.add(datagram)
        }
    }

    /** The latest arrival carried toward each end: a datagram arriving before it was reordered. */
    private val latest = mutableMapOf(End.Client to Long.MIN_VALUE, End.Server to Long.MIN_VALUE)

    /** When the first datagram in flight arrives, or [Long.MAX_VALUE] when none is. */
    fun nextArrival(): Long = if (inFlight.isEmpty()) Long.MAX_VALUE else inFlight.peek().arrives

    /** The next datagram that has arrived by [at], taken off the link, or null. */
    fun takeDue(at: Long): Wired? =
        if (inFlight.isNotEmpty() && inFlight.peek().arrives <= at) {
            counts.delivered++
            inFlight.poll()
        } else {
            null
        }

    /** Every datagram [from] sent that has not arrived is lost; returns how many. */
    fun loseInFlight(from: End): Int {
        val toward = other(from)
        val lost = inFlight.filter { it.to == toward }
        inFlight.removeAll(lost.toSet())
        counts.lost += lost.size
        return lost.size
    }

    /** What [from] sends is kept at the link from now on until [release] or [deliverHeldNow]. */
    fun hold(from: End) {
        holding += from
    }

    /** What [from] sent while held leaves now, in order, and arrives together: one receive batch at the other end. */
    fun release(from: End) {
        holding -= from
        val arrives = now() + propagation.getValue(other(from)).inWholeNanoseconds
        for (datagram in held.getValue(
            from,
        )) {
            inFlight.add(Wired(arrives, order++, datagram.to, datagram.bytes, datagram.port, datagram.source))
        }
        held.getValue(from).clear()
    }

    /**
     * What [from] sent while held leaves now in the opposite order to the one it was sent in, and arrives together as one
     * receive batch: the last datagram sent is the first the other end reads.
     */
    fun releaseReversed(from: End) {
        holding -= from
        val arrives = now() + propagation.getValue(other(from)).inWholeNanoseconds
        for (datagram in held.getValue(from).asReversed()) {
            inFlight.add(Wired(arrives, order++, datagram.to, datagram.bytes, datagram.port, datagram.source))
        }
        held.getValue(from).clear()
    }

    /** The first datagram [from] sent while held leaves now and arrives alone, as one receive batch; the rest stay held. */
    fun releaseFirst(from: End) {
        val first = held.getValue(from).removeFirstOrNull() ?: return
        val arrives = now() + propagation.getValue(other(from)).inWholeNanoseconds
        inFlight.add(Wired(arrives, order++, first.to, first.bytes, first.port, first.source))
    }

    /** What [from] sent while held, taken off the link in order for a caller to hand its socket at once. */
    fun takeHeld(from: End): List<Wired> {
        holding -= from
        return held.getValue(from).toList().also { held.getValue(from).clear() }
    }

    /** How many datagrams the link holds from [from]. */
    fun heldFrom(from: End): Int = held.getValue(from).size

    /** How many are in flight toward [to]. */
    fun inFlightToward(to: End): Int = inFlight.count { it.to == to }

    private fun other(end: End): End = if (end == End.Client) End.Server else End.Client

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
