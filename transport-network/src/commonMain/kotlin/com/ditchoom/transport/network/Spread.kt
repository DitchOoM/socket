@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * How long a pause between two tries really is: connections that lost their peer at the same moment, thousands at one server that went, do not
 * go on trying at the same moments, and do not come back together.
 */
@EngineApi
fun interface Spread {
    /** The pause to make where [pause] is meant, begun at [at]. */
    fun of(
        pause: Duration,
        at: Nanos,
    ): Duration

    companion object {
        /**
         * Pauses of a second and more are 0.8 to 1.2 times as long, as the connection's [name] and the time say; a shorter one is as meant,
         * so the first tries lose no time. The name holds the chance: it is drawn from the system's own randomness when the connection
         * begins, and every recording of the connection has it. So the same name and times give the same pauses again.
         */
        fun ofConnection(name: String): Spread {
            var own = FNV_BASE
            for (letter in name) own = (own xor letter.code.toLong()) * FNV_PRIME
            return Spread { pause, at ->
                val nanos = pause.inWholeNanoseconds
                if (nanos <
                    SHORTEST_NANOS
                ) {
                    pause
                } else {
                    (nanos - nanos / FIFTH + mixed(own xor at.raw).mod(2 * (nanos / FIFTH) + 1)).nanoseconds
                }
            }
        }

        /** Neighbouring numbers land far apart (the finaliser of SplitMix64). */
        private fun mixed(number: Long): Long {
            var z = number + GOLDEN
            z = (z xor (z ushr 30)) * MIX_FIRST
            z = (z xor (z ushr 27)) * MIX_SECOND
            return z xor (z ushr 31)
        }

        private const val SHORTEST_NANOS = 1_000_000_000L
        private const val FIFTH = 5L
        private const val FNV_BASE = -0x340d631b7bdddcdbL
        private const val FNV_PRIME = 0x100000001b3L
        private const val GOLDEN = -0x61c8864680b583ebL
        private const val MIX_FIRST = -0x40a7b892e31b1a47L
        private const val MIX_SECOND = -0x6b2fb644ecceee15L
    }
}
