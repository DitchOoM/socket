@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.address.Port
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The ports relays gave back lately: those who wrote to one do not know that it is over, and what they still send would arrive at the next
 * who gets it. So another port is given while there is one. It holds a moment for each port of the range at most. Any thread calls.
 */
internal class RelayPortsLeft {
    private val quietUntil = AtomicReference<Map<Int, Long>>(emptyMap())

    /** [port] is given back at [now], and rests for [nanos]. */
    fun leave(
        port: Port,
        now: Long,
        nanos: Long,
    ) {
        while (true) {
            val seen = quietUntil.load()
            if (quietUntil.compareAndSet(seen, seen.filterValues { it > now } + (port.number to now + nanos))) return
        }
    }

    fun rests(
        port: Port,
        now: Long,
    ): Boolean = (quietUntil.load()[port.number] ?: now) > now
}
