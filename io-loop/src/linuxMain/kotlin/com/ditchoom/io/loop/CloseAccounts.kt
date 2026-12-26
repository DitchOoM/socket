package com.ditchoom.io.loop

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Closes of sockets that have begun and not ended, whatever engine carries the sockets: a goodbye still draining counts. It knows nothing
 * of an engine: the ring's sockets reach one through [com.ditchoom.io.loop.uring.IoUringManager], a loop's through [SeatedDescriptor].
 */
internal class CloseAccounts {
    private val counted = MutableStateFlow(0)

    /** How many are under way. A socket nobody closed is not among them; a goodbye is bounded by its own limit. */
    val underWay: StateFlow<Int> get() = counted

    /** A close began on a descriptor. Paired with exactly one [ended]. */
    fun begun() = counted.update { it + 1 }

    /** The close [begun] counted is over: its descriptor is closed and uncounted, or it never had one. */
    fun ended() = counted.update { it - 1 }
}
