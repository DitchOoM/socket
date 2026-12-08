package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.HandshakeBudget
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.core.conn.Offer

/**
 * A client connection set up on the [setupLane] and not yet started: nothing has been sent. Its caller [start]s it, off
 * the lane; one whose caller left is [release]d where the lane hands it over.
 */
internal class UnstartedClient(
    val client: StartedClient,
    private val parts: ClientParts,
    private val watch: () -> Unit,
) {
    /** Places the connection on its loop, which sends its first flight, and starts what follows its network. */
    fun start() {
        parts.start()
        watch()
    }

    /** Ends a connection that was never started: the server's chain is let go, and the parts are freed here. */
    fun release() {
        client.letGo()
        parts.releaseUnstarted()
    }
}

/** A client connection set up on the [setupLane]; its handshake is still to complete once it is started. */
internal class StartedClient(
    val client: CoreClient,
    private val offer: Offer,
    private val check: ServerCheck,
) {
    /**
     * On the caller's own context, so neither its early data nor a verifier runs on the lane: parks until the handshake
     * completes and the server passed its check, running the [options]' early-data block where [ServerCheck.connected]
     * says.
     */
    suspend fun established(
        serverName: String,
        options: QuicOptions,
        budget: HandshakeBudget,
    ): CoreClient {
        check.connected(options.resumption, offer, serverName, options, budget)
        return client
    }

    /** Ends a connection whose connect failed or was cancelled after it started; the server's chain is let go. */
    fun abandon() {
        check.letGo()
        client.connection.closeNow(QuicError.NoError)
    }

    /** Lets go of the server's chain of a connection never started. */
    fun letGo() = check.letGo()
}
