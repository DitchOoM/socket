@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a datagram may go on now. */
internal enum class RateAnswer { Goes, TooFast }

/** The rates a datagram of one connection counts against, either way: the [connection]'s, its [client]'s and the whole [proxy]'s. Any thread asks. Allocates nothing. */
internal class TunnelRates(
    private val connection: TunnelRateGate,
    private val client: TunnelRateGate,
    private val proxy: TunnelRateGate,
    private val clock: Clock,
) {
    fun ask(octets: Int): RateAnswer {
        val now = clock.now().raw
        if (ofClient(octets, now) == RateAnswer.TooFast) return RateAnswer.TooFast
        return proxy.ask(octets, now)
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

        /** A datagram of the client's, for somebody who wrote to the relay. */
        fun leaving(octets: Int): RateAnswer {
            if (out.ask(octets, clock.now().raw) == RateAnswer.TooFast) return RateAnswer.TooFast
            return ask(octets)
        }

        /** A datagram of anybody's, for the client. */
        fun arriving(octets: Int): RateAnswer {
            val now = clock.now().raw
            if (into.ask(octets, now) == RateAnswer.TooFast) return RateAnswer.TooFast
            return ofClient(octets, now)
        }
    }
}

/** One [UdpTunnelRate], asked for every datagram that counts against it, by any thread. Allocates nothing. */
internal class TunnelRateGate(
    rate: UdpTunnelRate,
) {
    private val buckets: Buckets =
        when (rate) {
            UdpTunnelRate.Unlimited -> Buckets.None
            is UdpTunnelRate.PerSecond -> Buckets.Two(Bucket(rate.datagrams.toLong()), Bucket(rate.octets.inWholeBytes))
        }

    fun ask(
        octets: Int,
        now: Long,
    ): RateAnswer =
        when (buckets) {
            Buckets.None -> RateAnswer.Goes
            is Buckets.Two ->
                // An octet over the rate still counts as a datagram: a flood does not get cheaper by being large.
                if (buckets.datagrams.take(1, now) == RateAnswer.Goes) buckets.octets.take(octets.toLong(), now) else RateAnswer.TooFast
        }

    private sealed interface Buckets {
        data object None : Buckets

        class Two(
            val datagrams: Bucket,
            val octets: Bucket,
        ) : Buckets
    }

    /** A token bucket of [perSecond], [BURST_NANOS] deep, as the one moment it is full again: each unit moves that on by its share of a second. */
    private class Bucket(
        private val perSecond: Long,
    ) {
        private val fullAt = AtomicLong(Long.MIN_VALUE)

        fun take(
            units: Long,
            now: Long,
        ): RateAnswer {
            val cost = units * SECOND_NANOS / perSecond
            while (true) {
                val seen = fullAt.load()
                val from = maxOf(seen, now)
                // An idle bucket takes one of any size, or a rate below a datagram's would pass none.
                if (from != now && from + cost - now > BURST_NANOS) return RateAnswer.TooFast
                if (fullAt.compareAndSet(seen, from + cost)) return RateAnswer.Goes
            }
        }
    }

    private companion object {
        const val SECOND_NANOS = 1_000_000_000L
        const val BURST_NANOS = SECOND_NANOS / 10
    }
}
