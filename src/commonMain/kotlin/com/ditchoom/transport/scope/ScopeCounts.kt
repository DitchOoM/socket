@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.transport

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update

/**
 * An endpoint (a client connect, a listener) that tallies what it holds open: the sockets it opened and has not closed, and
 * the connections it made and has not released. The tallies are the endpoint's own, started at zero with it; an owner that
 * takes the endpoint sums them in [ScopeCounts].
 */
@InternalSocketApi
interface Counted {
    /** Sockets this endpoint opened and has not yet closed. */
    val openLinks: StateFlow<Int>

    /** Connections this endpoint made and has not yet released. */
    val liveConns: StateFlow<Int>
}

/**
 * What an owner's endpoints hold: the sum of the sockets they have open and of the connections they have not released. It
 * is read as flows a caller awaits (`openLinks.first { it == 0 }`), so "this owner's sockets are gone" is told by the last
 * close and not waited out. Nothing here is on a packet's path: a tally moves once per socket and once per connection.
 */
@InternalSocketApi
class ScopeCounts internal constructor() {
    /** The endpoints still taking work, and those that ended but may still have a socket to close or a connection to release. */
    private class Held(
        val active: List<Counted>,
        val retired: List<Counted>,
    ) {
        val all: List<Counted> get() = active + retired
    }

    // Each change restarts the sums over what is held now.
    private val changes = MutableStateFlow(Held(emptyList(), emptyList()))

    /** Sockets open across this owner's endpoints. */
    val openLinks: Flow<Int> = summed { it.openLinks }

    /** Connections made and not yet released across this owner's endpoints. */
    val liveConns: Flow<Int> = summed { it.liveConns }

    /**
     * Counts [endpoint] in the sums. Disposing the handle says the endpoint ended: it stays counted until its own tallies are
     * back to zero (its socket closes after its connection ended), and is dropped at the next attach after that.
     */
    fun attach(endpoint: Counted): DisposableHandle {
        changes.update { held ->
            Held(held.active + endpoint, held.retired.filter { it.openLinks.value != 0 || it.liveConns.value != 0 })
        }
        return DisposableHandle {
            changes.update { held -> if (endpoint in held.active) Held(held.active - endpoint, held.retired + endpoint) else held }
        }
    }

    private fun summed(of: (Counted) -> StateFlow<Int>): Flow<Int> =
        changes
            .flatMapLatest { held ->
                val endpoints = held.all
                if (endpoints.isEmpty()) flowOf(0) else combine(endpoints.map(of)) { it.sum() }
            }.distinctUntilChanged()
}
