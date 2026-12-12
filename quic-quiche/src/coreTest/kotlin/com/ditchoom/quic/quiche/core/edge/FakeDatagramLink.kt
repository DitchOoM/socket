package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.testing.OrderedQueue
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

/**
 * The one hostile network the shared QUIC tests run over: two ends joined by a link on a caller's virtual clock, which
 * every test target compiles and runs the same. It decides only what the network does to a datagram that an end's io
 * handed it; the io fakes ([VirtualPair]'s sockets, a test's own) keep what a socket does.
 *
 * What a link does, each way on its own ([impairment] of the end the datagrams travel toward):
 * - **delay and jitter**: a datagram arrives [Impairment.oneWay] plus a draw from `0..jitter` after it was sent, so
 *   jitter alone reorders;
 * - **loss**: a rate in parts per thousand, in bursts of [Impairment.lossBurst], and exact ones: the next [dropNext], the
 *   n-th datagram sent ([dropNth]), everything in flight ([loseInFlight]);
 * - **reordering**: a rate in parts per thousand of datagrams held back [Impairment.reorderBy], so later ones pass them;
 * - **duplication**: a rate in parts per thousand delivered twice, the second [Impairment.duplicateGap] after the first;
 * - **MTU**: the largest datagram it carries ([mtu]); a larger one is lost, as DF makes it, and a test may change it
 *   mid-flow;
 * - **rebinding**: a NAT that gives an end's datagrams another source from now on ([rebind]);
 * - **holding**: what an end sends is kept at the link until [release] (arrives together) or [deliverHeldNow].
 *
 * Every draw comes from one seeded [Random], so a seed and a script replay to the same fates; tests never read the
 * connection ids or tokens, which the production entropy owns. The link counts what it did ([counts]).
 */
internal class FakeDatagramLink(
    /** Virtual nanoseconds now: the clock the link's arrivals are stamped on. */
    private val now: () -> Long,
    seed: Long = 1L,
) {
    private val random = Random(seed)

    /** What the link does to the datagrams travelling toward one end. */
    class Impairment {
        /** The delay every datagram takes: the link's propagation. */
        var oneWay: Duration = ZERO

        /** Up to this much more, drawn per datagram: any jitter can reorder. */
        var jitter: Duration = ZERO

        /** Parts per thousand lost, each loss taking [lossBurst] datagrams in a row. */
        var lossPerMille: Int = 0
        var lossBurst: Int = 1

        /** Parts per thousand held back [reorderBy], so the datagrams after them arrive first. */
        var reorderPerMille: Int = 0
        var reorderBy: Duration = ZERO

        /** Parts per thousand delivered twice, the copy [duplicateGap] after the datagram. */
        var duplicatePerMille: Int = 0
        var duplicateGap: Duration = ZERO

        /** The next this many datagrams sent toward this end are lost, whatever the rates. */
        var dropNext: Int = 0
        internal var burstLeft: Int = 0
        internal var sent: Long = 0
    }

    private val impairments = mapOf(End.Client to Impairment(), End.Server to Impairment())

    /** The impairment of what travels toward [end]. */
    fun impairment(toward: End): Impairment = impairments.getValue(toward)

    /** Sets [change] on what travels toward each end. */
    fun both(change: Impairment.() -> Unit) {
        for (impairment in impairments.values) impairment.change()
    }

    /** The delay both ways: a test may change it, and datagrams sent after take the new one. */
    var oneWay: Duration
        get() = impairments.getValue(End.Server).oneWay
        set(value) = both { oneWay = value }

    /** The largest datagram the link carries, its MTU less the headers; a larger one is sent and lost, as DF makes it. */
    var mtu: Int = Int.MAX_VALUE

    /** The 1-based numbers, counted per direction from the link's start, of datagrams sent that are lost. */
    private val dropNth = mapOf(End.Client to HashSet<Long>(), End.Server to HashSet())

    /** The datagram sent toward [toward] as the [nth] since the link began is lost. */
    fun dropNth(
        toward: End,
        nth: Long,
    ) {
        dropNth.getValue(toward).add(nth)
    }

    /** The next [count] datagrams sent by [from] are lost. */
    fun dropNext(
        from: End,
        count: Int,
    ) {
        impairment(other(from)).dropNext = count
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
        var reordered = 0L
            internal set
    }

    val counts = Counts()
    private val inFlight = OrderedQueue<Wired>(compareBy<Wired>({ it.arrives }, { it.order }))
    private var order = 0L

    private val held = mapOf(End.Client to ArrayList<Wired>(), End.Server to ArrayList())
    private val holding = HashSet<End>()

    /**
     * Whether the link carries a [size]-byte datagram [from] sent: the MTU, then the scripted and drawn losses, which each
     * count it. A datagram not admitted is lost.
     */
    fun admit(
        from: End,
        size: Int,
    ): Boolean {
        val toward = impairment(other(from))
        counts.sent++
        toward.sent++
        if (size > mtu) {
            counts.lostToMtu++
            counts.lost++
            return false
        }
        val scripted = toward.dropNext > 0 || toward.sent in dropNth.getValue(other(from))
        if (toward.dropNext > 0) toward.dropNext--
        val drawn =
            when {
                toward.burstLeft > 0 -> {
                    toward.burstLeft--
                    true
                }
                toward.lossPerMille > 0 && random.nextInt(PER_MILLE) < toward.lossPerMille -> {
                    toward.burstLeft = toward.lossBurst - 1
                    true
                }
                else -> false
            }
        if (scripted || drawn) {
            counts.lost++
            return false
        }
        return true
    }

    /**
     * Puts a datagram [from] sent, which [admit] carried, on the link toward the other end: delayed, jittered, perhaps held
     * back or twice. A held end keeps it until [release].
     */
    fun carry(
        from: End,
        bytes: ByteArray,
        port: Int,
        source: PathKey,
    ) {
        val to = other(from)
        val toward = impairment(to)
        val seen = rebinds[from] ?: source
        var delay = toward.oneWay.inWholeNanoseconds
        if (toward.jitter > ZERO) delay += random.nextLong(toward.jitter.inWholeNanoseconds + 1)
        if (toward.reorderPerMille > 0 && random.nextInt(PER_MILLE) < toward.reorderPerMille) {
            delay += toward.reorderBy.inWholeNanoseconds
            counts.reordered++
        }
        val copies =
            if (toward.duplicatePerMille > 0 && random.nextInt(PER_MILLE) < toward.duplicatePerMille) {
                counts.duplicated++
                2
            } else {
                1
            }
        for (copy in 0 until copies) {
            val extra = if (copy == 0) 0L else toward.duplicateGap.inWholeNanoseconds
            val datagram = Wired(now() + delay + extra, order++, to, bytes, port, seen)
            if (from in holding) held.getValue(from).add(datagram) else inFlight.add(datagram)
        }
    }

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
        val arrives = now() + impairment(other(from)).oneWay.inWholeNanoseconds
        for (datagram in held.getValue(
            from,
        )) {
            inFlight.add(Wired(arrives, order++, datagram.to, datagram.bytes, datagram.port, datagram.source))
        }
        held.getValue(from).clear()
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
        const val PER_MILLE = 1000
    }
}
