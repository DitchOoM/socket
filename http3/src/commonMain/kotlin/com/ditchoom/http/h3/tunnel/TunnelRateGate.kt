@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a datagram may go on now. */
internal enum class RateAnswer { Goes, TooFast }

/**
 * One rate that several use at once, and what [mine] is one of them sure of: its even part. What the others leave of theirs it may have too.
 */
internal class SharedRate(
    val all: TunnelRateGate,
    val mine: RateShare,
)

/**
 * The rates a datagram of one connection counts against, either way: the [connection]'s, its [client]'s and the whole [proxy]'s. Any thread
 * asks. Allocates nothing.
 *
 * Each way of a tunnel or relay is sure of its even part of the narrowest of them: a rate, by the clients, their connections and those ways
 * that are open. A datagram within it always goes, and counts. One over it goes where the rate has room left, so a flood takes what nobody
 * else uses and no more. Those sure parts together are no more than the rate, so all together pass at most a tenth of a second's over it.
 */
internal class TunnelRates(
    private val connection: TunnelRateGate,
    private val client: SharedRate,
    private val proxy: SharedRate,
    private val clock: Clock,
) {
    private val tunnel = RateShare.from(clock.now().raw)

    /** A datagram of the one tunnel these rates are for. */
    fun ask(octets: Int): RateAnswer = through(octets, clock.now().raw, tunnel)

    private fun through(
        octets: Int,
        now: Long,
        mine: RateShare,
    ): RateAnswer {
        val ways = connection.sharers * client.all.sharers * proxy.all.sharers
        val datagram = maxOf(sureDatagram(), proxy.all.datagram(ways))
        val size = maxOf(sureOctets(octets), proxy.all.octets(octets, ways))
        if (mine.take(datagram, size, now) == RateAnswer.Goes) {
            countForClient(octets, now)
            proxy.count(octets, now)
            return RateAnswer.Goes
        }
        return if (ofClient(octets, now) == RateAnswer.TooFast) RateAnswer.TooFast else proxy.ask(octets, now)
    }

    /** The same without the proxy's rate. */
    private fun arrives(
        octets: Int,
        now: Long,
        mine: RateShare,
    ): RateAnswer {
        if (mine.take(sureDatagram(), sureOctets(octets), now) == RateAnswer.TooFast) return ofClient(octets, now)
        countForClient(octets, now)
        return RateAnswer.Goes
    }

    private fun sureDatagram(): Long =
        maxOf(connection.datagram(connection.sharers), client.all.datagram(connection.sharers * client.all.sharers))

    private fun sureOctets(octets: Int): Long =
        maxOf(connection.octets(octets, connection.sharers), client.all.octets(octets, connection.sharers * client.all.sharers))

    private fun countForClient(
        octets: Int,
        now: Long,
    ) {
        connection.count(octets, now)
        client.count(octets, now)
    }

    // The narrowest first: what a connection has over its own rate takes nothing from the others.
    private fun ofClient(
        octets: Int,
        now: Long,
    ): RateAnswer = if (connection.ask(octets, now) == RateAnswer.TooFast) RateAnswer.TooFast else client.ask(octets, now)

    /**
     * These rates for one relay, which has [each] of its own for either way. What the client sends counts as a tunnel's does. What arrives was
     * sent by anybody, without a login: it counts against this client alone and never against the proxy, whose rate every other client shares.
     */
    inner class OfRelay(
        each: UdpTunnelRate,
    ) {
        private val out = TunnelRateGate(each)
        private val into = TunnelRateGate(each)
        private val arriving = RateShare.from(clock.now().raw)

        /** A datagram of the client's, for somebody who wrote to the relay. */
        fun leaving(octets: Int): RateAnswer {
            val now = clock.now().raw
            return if (out.ask(octets, now) == RateAnswer.TooFast) RateAnswer.TooFast else through(octets, now, tunnel)
        }

        /** A datagram of anybody's, for the client. */
        fun arriving(octets: Int): RateAnswer {
            val now = clock.now().raw
            return if (into.ask(octets, now) == RateAnswer.TooFast) RateAnswer.TooFast else arrives(octets, now, arriving)
        }
    }

    companion object {
        /** The ways of a relay: each is sure of its own part, so what strangers send leaves what the client sends alone. */
        const val WAYS_OF_A_RELAY = 2
        const val WAYS_OF_A_TUNNEL = 1
    }
}

/** One [UdpTunnelRate], asked for every datagram that counts against it, by any thread. Allocates nothing. */
internal class TunnelRateGate(
    rate: UdpTunnelRate,
) {
    private val buckets: Buckets =
        when (rate) {
            UdpTunnelRate.Unlimited -> Buckets.None
            is UdpTunnelRate.PerSecond -> Buckets.Two(rate.datagrams.toLong(), rate.octets.inWholeBytes)
        }
    private val open = AtomicInt(0)

    /** Among how many the rate is even: those who use it now, the one that asks among them. */
    val sharers: Long get() = open.load().coerceAtLeast(1).toLong()

    /** [by] more use this rate, or fewer. */
    fun shared(by: Int) = open.addAndFetch(by).let { }

    fun ask(
        octets: Int,
        now: Long,
    ): RateAnswer =
        when (buckets) {
            Buckets.None -> RateAnswer.Goes
            // An octet over the rate still counts as a datagram: a flood does not get cheaper by being large.
            is Buckets.Two -> buckets.used.take(datagram(1), octets(octets, 1), now)
        }

    /** A datagram that goes whatever this rate has left. */
    fun count(
        octets: Int,
        now: Long,
    ) = when (buckets) {
        Buckets.None -> Unit
        is Buckets.Two -> buckets.used.add(datagram(1), octets(octets, 1), now)
    }

    /** How long one datagram takes at this rate's even part among [among]. */
    fun datagram(among: Long): Long =
        when (buckets) {
            Buckets.None -> 0L
            is Buckets.Two -> nanos(1L, buckets.datagrams, among)
        }

    fun octets(
        octets: Int,
        among: Long,
    ): Long =
        when (buckets) {
            Buckets.None -> 0L
            is Buckets.Two -> nanos(octets.toLong(), buckets.octets, among)
        }

    private fun nanos(
        units: Long,
        perSecond: Long,
        among: Long,
    ): Long = minOf(units * SECOND_NANOS / perSecond, MOST_NANOS / among) * among

    private sealed interface Buckets {
        data object None : Buckets

        class Two(
            val datagrams: Long,
            val octets: Long,
        ) : Buckets {
            val used = RateShare.full()
        }
    }

    private companion object {
        const val SECOND_NANOS = 1_000_000_000L

        /** Thirty years: a datagram takes no longer at any rate, so that a moment after now always fits a [Long]. */
        const val MOST_NANOS = 1_000_000_000_000_000_000L
    }
}

/**
 * What was used, of a rate or of somebody's part of one: a token bucket for datagrams and one for octets, each [BURST_NANOS] deep and kept as
 * the one moment it is full again, which each datagram moves on by the time it takes.
 */
internal class RateShare private constructor(
    fullAt: Long,
) {
    private val datagrams = AtomicLong(fullAt)
    private val octets = AtomicLong(fullAt)

    fun take(
        datagram: Long,
        size: Long,
        now: Long,
    ): RateAnswer = if (datagrams.take(datagram, now) == RateAnswer.Goes) octets.take(size, now) else RateAnswer.TooFast

    fun add(
        datagram: Long,
        size: Long,
        now: Long,
    ) {
        datagrams.add(datagram, now)
        octets.add(size, now)
    }

    private fun AtomicLong.take(
        cost: Long,
        now: Long,
    ): RateAnswer {
        while (true) {
            val seen = load()
            val from = maxOf(seen, now)
            // An idle bucket takes one of any size, or a rate below a datagram's would pass none.
            if (from != now && from + cost - now > BURST_NANOS) return RateAnswer.TooFast
            if (compareAndSet(seen, from + cost)) return RateAnswer.Goes
        }
    }

    private fun AtomicLong.add(
        cost: Long,
        now: Long,
    ) {
        while (true) {
            val seen = load()
            if (compareAndSet(seen, maxOf(seen, now) + cost)) return
        }
    }

    companion object {
        /** A rate nobody used yet. */
        fun full() = RateShare(Long.MIN_VALUE)

        /** A part somebody has from [now] on. It starts empty, so nobody has more by closing and opening again. */
        fun from(now: Long) = RateShare(now + BURST_NANOS)

        private const val BURST_NANOS = 100_000_000L
    }
}

/** What [mine] uses of [SharedRate.all] is its own part first, then what others leave. */
private fun SharedRate.ask(
    octets: Int,
    now: Long,
): RateAnswer {
    val among = all.sharers
    if (mine.take(all.datagram(among), all.octets(octets, among), now) == RateAnswer.TooFast) return all.ask(octets, now)
    all.count(octets, now)
    return RateAnswer.Goes
}

/** A datagram that goes: it counts for all, and for the part of this one. */
private fun SharedRate.count(
    octets: Int,
    now: Long,
) {
    val among = all.sharers
    mine.add(all.datagram(among), all.octets(octets, among), now)
    all.count(octets, now)
}
