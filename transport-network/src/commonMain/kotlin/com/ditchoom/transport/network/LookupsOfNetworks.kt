package com.ditchoom.transport.network

import com.ditchoom.transport.NetworkLookup
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What looks names up on each of the networks asked for last, [MOST] of them: a device is on fewer at once, and a network that left is not kept long. */
@OptIn(ExperimentalAtomicApi::class)
internal class LookupsOfNetworks {
    private class Kept(
        val handle: Long,
        val lookup: NetworkLookup,
    )

    /** The network asked for last is the first. */
    private val kept = AtomicReference<List<Kept>>(emptyList())

    /** The lookup of the network [handle], [made] where none is kept. */
    fun on(
        handle: Long,
        made: () -> NetworkLookup,
    ): NetworkLookup {
        while (true) {
            val now = kept.load()
            val known = now.firstOrNull { it.handle == handle }
            if (known != null && now.first() === known) return known.lookup
            val next = known ?: Kept(handle, made())
            if (kept.compareAndSet(now, listOf(next) + now.filter { it !== known }.take(MOST - 1))) return next.lookup
        }
    }

    private companion object {
        const val MOST = 4
    }
}
