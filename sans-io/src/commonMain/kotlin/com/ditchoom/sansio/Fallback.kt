package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.outcome.Failure
import kotlin.concurrent.atomics.AtomicInt

/**
 * A chain of transports to one peer, tried in order on each dial: a rung whose link ends before the session's machine
 * is reached (refused, unreachable, a carrier's handshake refused or silent) gives way to the next. The chain starts at
 * the rung that last reached the machine, and records it only then. Answers the reached rung's end, or the last rung's.
 */
@ExperimentalSansIoApi
public class Fallback private constructor(
    private val rungs: Array<out Transport>,
) : Transport {
    private val preferred = AtomicInt(0)

    /** The one clock every rung shares. */
    override val clock: Clock = rungs[0].clock

    /** The memory of the rung that last reached the machine: the one the session's next dial starts on. */
    override val memory: BufferFactory get() = rungs[preferred.load()].memory

    override suspend fun run(session: Driven): Failure {
        val start = preferred.load()
        var tried = 0
        while (true) {
            val i = (start + tried) % rungs.size
            val attempt = session.attempt()
            val end = rungs[i].run(attempt)
            if (attempt.reachedTop()) {
                preferred.store(i)
                return end
            }
            tried++
            if (tried == rungs.size || session.isAbandoned()) return end
        }
    }

    /** The first rung's: the rungs share one config. */
    override fun watch(): Watch = rungs[0].watch()

    /** The first rung's: the rungs share one config. */
    override fun replay(): Replaying = rungs[0].replay()

    /** The first rung's: the rungs share one config. */
    override fun misused(mistake: DueNotAhead): Unit = rungs[0].misused(mistake)

    /** The first rung's: the rungs share one network. */
    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ): Unit = rungs[0].idle(until, redial)

    override fun toString(): String = "Fallback(${rungs.joinToString()})"

    public companion object {
        /**
         * [first], then each of [more], in order.
         *
         * @throws MixedClocks when a rung reads another clock than [first]'s.
         */
        public fun of(
            first: Transport,
            vararg more: Transport,
        ): Fallback {
            for (rung in more) if (rung.clock !== first.clock) throw MixedClocks(first.clock, rung.clock)
            return Fallback(arrayOf(first, *more))
        }
    }
}

/** A [Fallback] was given rungs that read different clocks: [first]'s and [other]. A session has one clock. */
@ExperimentalSansIoApi
public class MixedClocks(
    public val first: Clock,
    public val other: Clock,
) : IllegalArgumentException()
