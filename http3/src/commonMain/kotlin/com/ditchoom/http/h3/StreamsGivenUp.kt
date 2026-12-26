@file:OptIn(ExperimentalAtomicApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.sansio.Clock
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The streams of one connection that this side read no further because the peer sent too much of what a reader ignores ([IgnoredInput]):
 * a request or its answer, a session, a stream of an unknown type. Each costs what [IgnoredInput.MOST] bytes cost, so their number is bounded
 * too (RFC 9114 §10.5), as HTTP/2 bounds the resets of a connection and with its numbers (`H2AbuseLimits.resets`): [AT_ONCE] at once,
 * [PER_SECOND] more each second. The one after ends the connection. A peer that pads or greases its streams has none.
 *
 * Counted by the handlers of all streams at once.
 */
internal class StreamsGivenUp(
    private val clock: Clock,
) {
    /** When the bucket is full again: each stream moves it one [REFILL] on, and it is never further off than [AT_ONCE] of them. */
    private val fullAt = AtomicLong(Long.MIN_VALUE)

    /** One more stream was given up. */
    fun count(): AfterGivingUp {
        while (true) {
            val now = clock.now().raw
            val seen = fullAt.load()
            val next = maxOf(seen, now) + REFILL
            if (next - now > AT_ONCE * REFILL) return AfterGivingUp.ConnectionEnds
            if (fullAt.compareAndSet(seen, next)) return AfterGivingUp.ConnectionGoesOn
        }
    }

    companion object {
        const val AT_ONCE = 200
        const val PER_SECOND = 33
        private const val REFILL = 1_000_000_000L / PER_SECOND
    }
}

/** What becomes of a connection of which a stream was given up. */
internal enum class AfterGivingUp {
    ConnectionGoesOn,

    /** Too many were: it is closed with H3_EXCESSIVE_LOAD. */
    ConnectionEnds,
}

/** The violation of a peer that [StreamsGivenUp] ends the connection of. */
internal fun tooManyGivenUp(): Http3Violation = Http3Violation.Abuse.TooManyStreamsGivenUp(StreamsGivenUp.AT_ONCE)
