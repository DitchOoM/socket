package com.ditchoom.transport.datagram

import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred

/**
 * Whether the system has a closed socket's descriptor back, and with it the port. A plain `close()` cannot wait, so it may return while the
 * socket is still held: by a receive that is on its way out, or by the loop that watched it. Whoever lets go last tells it here, once, and a
 * suspending close waits for it.
 */
@InternalSocketApi
class SocketGone {
    private val told = CompletableDeferred<Unit>()

    val isGone: Boolean get() = told.isCompleted

    /** The descriptor is closed. Any thread. */
    fun tell() {
        told.complete(Unit)
    }

    suspend fun await() = told.await()
}

/** A socket that says when the system has it back. One that does not is given back by its `close()` itself. */
@InternalSocketApi
interface TellsWhenGone {
    val gone: SocketGone
}
