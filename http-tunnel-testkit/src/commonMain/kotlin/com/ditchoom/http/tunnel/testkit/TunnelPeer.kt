package com.ditchoom.http.tunnel.testkit

import com.ditchoom.io.BidiStream

/**
 * The server a tunnel opener talks to, scripted by the test: one connection, its protocol's own bytes, and the tunnel's server end
 * as a plain [BidiStream] so that io's stream contract can be run on the two ends of a tunnel.
 */
public interface TunnelPeer {
    /** The request the peer read, as text (HTTP/1.1: the head; HTTP/2: what was decoded of the stream's HEADERS). Set by [accept] and [refuse]. */
    public val request: String

    /**
     * Reads the client's request and opens the tunnel (101 for an Upgrade, 2xx otherwise); the stream is the server's end of it:
     * what the client writes is read here, and what is written here reaches the client.
     */
    public suspend fun accept(): BidiStream

    /** Reads the client's request and answers it with a final [status] that does not open a tunnel. */
    public suspend fun refuse(status: Int)

    /** The server ends the tunnel abruptly, both directions: the connection resets (HTTP/1.1) or RST_STREAM goes (HTTP/2). Call after [accept]. */
    public fun reset()

    /** The connection is lost under the client, before or after the tunnel opened. */
    public fun lose()
}
