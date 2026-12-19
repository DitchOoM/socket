package com.ditchoom.tcp

import kotlinx.coroutines.channels.Channel

/**
 * A server handler that ends its connection with a reset (a throw) waits here for the client to hold that connection.
 *
 * The server takes a connection when the kernel completes the handshake, which can be before the client's connect has seen it
 * complete. A reset sent in that window fails the connect, which is a connect that failed, not a connection that ended. Each
 * client calls [holds] once its connect returned; each handler calls [awaitAClient] before it throws, so the reset can only
 * reach a connection the client holds. One signal per connection: connections are made one after another, so a handler takes the
 * signal of the client it serves.
 */
internal class ClientsHold {
    private val held = Channel<Unit>(Channel.UNLIMITED)

    /** The client's connect returned: its connection is held. */
    fun holds() {
        held.trySend(Unit)
    }

    /** Returns once a client holds a connection no handler has waited for yet. */
    suspend fun awaitAClient() {
        held.receive()
    }
}
