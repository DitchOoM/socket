package com.ditchoom.http.h2

import com.ditchoom.http.ExperimentalHttpApi

/**
 * Counts events against an [H2Rate] on the connection's clock, allocating nothing: a token bucket whose tokens are kept in
 * billionths, so a refill of `perSecond` tokens a second adds `perSecond` of them for each nanosecond that passed.
 */
@OptIn(ExperimentalHttpApi::class)
internal sealed class Meter {
    /** Events counted so far. */
    var events = 0L
        protected set

    /** The events the bucket holds at once, or [Long.MAX_VALUE] for no bound. */
    abstract val limit: Long

    /** Counts one event at [now] (nanoseconds): false when the bucket is empty, which is the limit. */
    abstract fun spend(now: Long): Boolean

    /** Whether an event at [now] would find the bucket not empty; counts nothing. */
    abstract fun has(now: Long): Boolean

    private class Unmetered : Meter() {
        override val limit: Long get() = Long.MAX_VALUE

        override fun spend(now: Long): Boolean {
            events++
            return true
        }

        override fun has(now: Long): Boolean = true
    }

    private class Bucketed(
        private val burst: Int,
        private val perSecond: Int,
    ) : Meter() {
        private val capacity = burst.toLong() * TOKEN
        private var tokens = capacity
        private var last = 0L
        private var started = Owed.No

        override val limit: Long get() = burst.toLong()

        override fun spend(now: Long): Boolean {
            events++
            refill(now)
            if (tokens < TOKEN) return false
            tokens -= TOKEN
            return true
        }

        override fun has(now: Long): Boolean {
            refill(now)
            return tokens >= TOKEN
        }

        private fun refill(now: Long) {
            if (started == Owed.No) {
                started = Owed.Yes
                last = now
            }
            val elapsed = now - last
            last = now
            if (elapsed > 0) {
                tokens = if (elapsed >= (capacity - tokens) / perSecond + 1) capacity else minOf(capacity, tokens + elapsed * perSecond)
            }
        }
    }

    companion object {
        private const val TOKEN = 1_000_000_000L

        fun of(rate: H2Rate): Meter =
            when (rate) {
                H2Rate.Unlimited -> Unmetered()
                is H2Rate.Bucket -> Bucketed(rate.burst, rate.perSecond)
            }
    }
}
