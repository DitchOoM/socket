@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: whether a direction works.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.NO_RTT_NANOS
import com.ditchoom.transport.network.AskedAt
import com.ditchoom.transport.network.RouteSilence
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Whose packets the peer's acknowledgements may be for: quiche counts those of all paths together. */
internal enum class Acks {
    /** Of the path that carries: nothing else was sent. */
    OfThePath,

    /** A second path is asked beside it, or a landing is not settled: the peer may have acknowledged a question that went there. */
    OfAnyPath,
}

/** Whether the peer acknowledged anything of ours in the time a path has for it. */
internal enum class Reached { Yes, No }

/**
 * Whether what a client sends on its path reaches the peer. A datagram that comes shows that the peer's direction works; only an
 * acknowledgement of a packet of ours shows that our own does. What was sent and acknowledged is counted
 * by quiche, for all paths together: while a second path is asked no path is said not to carry, and what is acknowledged then counts for none.
 * The round trip is each path's own, and only an acknowledgement of a packet sent there changes it: that takes a path back which was given up.
 *
 * An acknowledgement is waited for at least two of the path's round trips, and of the last path's while its answers may still come: the next
 * port on a network that takes seconds is no faster, and has no measure of its own yet.
 *
 * quiche is asked at most once a second as datagrams come, and once more before the path is said not to carry: never for each datagram. No
 * wake is asked for, as a path that is heard is served, and one that is not is silent long before.
 */
@Confined
internal class PathProof(
    private val facts: PathFacts,
    threshold: SilenceThreshold,
) {
    /** Whether [acked] was read while nothing but the path that carries was in use. */
    private enum class Count { Current, Mixed }

    private val asks = RouteSilence(threshold.proofLimit)
    private val usual = threshold.proofTime

    private var acked = 0L
    private var count = Count.Mixed
    private var readAt = Nanos(0L)

    /** The round trip of the path that carries, as quiche had it when the path was last in doubt or beside another, and of the one before. */
    private var roundTrip = 0L
    private var measuredAt = Nanos(0L)
    private var roundTripBefore = 0L
    private var beforeUntil = Nanos(0L)

    /** When the first of what the peer has not acknowledged was sent. */
    val since: AskedAt get() = asks.since

    /** The peer was sent something at [now] that it must acknowledge. */
    fun asked(now: Nanos) {
        if (count == Count.Mixed) read(now)
        asks.asked(now.sansio())
    }

    /** Nobody was here to listen, or more than one path is in use: what was sent before proves nothing, for or against. */
    fun begin() {
        asks.forget()
        count = Count.Mixed
    }

    /** quiche read a datagram of the path at [now]. */
    fun heard(
        now: Nanos,
        acks: Acks,
    ) {
        when (acks) {
            Acks.OfAnyPath -> {
                begin()
                if (now - measuredAt >= READS_APART_NANOS) measured(now)
                return
            }
            Acks.OfThePath -> Unit
        }
        if (asks.unanswered > 0L && now - readAt >= READS_APART_NANOS) read(now)
    }

    /** Whether the peer still acknowledges what it is sent, at [now]; quiche is asked only once it is in doubt. */
    fun reached(
        now: Nanos,
        acks: Acks,
    ): Reached {
        when (acks) {
            Acks.OfAnyPath -> return Reached.Yes.also { begin() }
            Acks.OfThePath -> Unit
        }
        if (!asks.silentAt(usual).isBy(now.sansio())) return Reached.Yes
        if (now - measuredAt >= READS_APART_NANOS) measured(now)
        return if (asks.silentAt(limitAt(now)).isBy(now.sansio())) read(now) else Reached.Yes
    }

    /** Whether the peer has acknowledged anything since the path was said not to carry. */
    fun again(
        now: Nanos,
        acks: Acks,
    ): Reached =
        when (acks) {
            Acks.OfAnyPath -> {
                count = Count.Mixed
                val was = roundTrip
                measured(now)
                if (roundTrip == was) Reached.No else Reached.Yes.also { asks.forget() }
            }
            Acks.OfThePath -> read(now)
        }

    /** Another path carries from [now]. */
    fun newPath(now: Nanos) {
        roundTripBefore = roundTrip
        beforeUntil = now + ROUND_TRIPS * roundTrip
        roundTrip = 0L
        begin()
    }

    private fun measured(now: Nanos) {
        measuredAt = now
        val nanos = facts.activeRttNanos()
        if (nanos != NO_RTT_NANOS) roundTrip = nanos
    }

    private fun read(now: Nanos): Reached {
        readAt = now
        val total = facts.ackedBytes()
        val seen = acked
        acked = total
        return when (count) {
            // A first count is what the next is held against, taken before anything of the path is out, and says nothing itself.
            Count.Mixed -> {
                count = Count.Current
                Reached.No
            }
            Count.Current -> if (total == seen) Reached.No else Reached.Yes.also { asks.forget() }
        }
    }

    private fun limitAt(now: Nanos): Duration {
        val longest = if (now < beforeUntil) maxOf(roundTrip, roundTripBefore) else roundTrip
        return maxOf(usual.inWholeNanoseconds, ROUND_TRIPS * longest).nanoseconds
    }

    private companion object {
        const val READS_APART_NANOS = 1_000_000_000L
        const val ROUND_TRIPS = 2L
    }
}
