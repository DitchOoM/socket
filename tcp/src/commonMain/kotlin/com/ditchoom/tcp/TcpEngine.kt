package com.ditchoom.tcp

import com.ditchoom.io.BidiStream
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.Tls

/**
 * What a TCP connection runs on: the engine that moves its bytes. Ours (a loop over non-blocking sockets, Network.framework, Node,
 * epoll and io_uring), a test's, or one over an outsider's [com.ditchoom.io.ByteLink]. An app never holds one: what it
 * holds is the [TcpConnection] made over it, which keeps the rules once (what [TcpConnection.life] says, what an end is) whatever runs
 * underneath, and takes its two hot parts, [scopedReads] and [scopedSends], from the engine once, so that a read or a write goes straight to them.
 *
 * Under the class sit the wrappers too: a recording of a network's connections, a test's fake, the interceptors: each one is an engine
 * over another engine, and the class over it is the only type an app sees.
 */
@OptIn(ExperimentalIoApi::class)
@InternalSocketApi
@SubclassOptInRequired(InternalSocketApi::class)
interface TcpEngine : BidiStream {
    /** What the write verbs, and the pump of a machine, send through. */
    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ChunkedSends

    /**
     * What this engine can do beyond reads and writes, said once and whole: a side that an engine forgot to say is a compile error here,
     * not a cast that finds nothing.
     */
    val given: EngineGiven

    /** Whether this side has its socket and did not close it: what [TcpConnection.life] is made of beside what the reads saw. */
    val isOpen: Boolean

    /**
     * What this engine knows of what it handed to the system, asked when the link is over or is about to be cut (see [ArrivalAtClose]): every
     * byte arrived and the goodbye finished, this much is missing, or it cannot tell. There is no default: an engine says which it is,
     * and one with no acknowledgement counter says [ArrivalAtClose.Unseen], so a close over it never reports `Clean`. What is still queued in
     * the library is not this engine's to say (the connection counts it). Any thread; never suspends.
     */
    fun arrivalAtClose(): ArrivalAtClose

    /**
     * Returns at once: the connection ends gracefully in the background (see [TcpConnection.close]). Idempotent.
     */
    suspend fun close()

    /** The local port this engine's socket is bound to, as the system tells it now. */
    suspend fun localPort(): ConnectionPort

    /** The port of the peer. */
    suspend fun remotePort(): ConnectionPort

    /** The TLS this engine carries: [Tls.Negotiated] once a handshake completed, else [Tls.None]. */
    val tls: Tls

    /** Cuts the connection now with a reset; never suspends and is safe from any thread. See [TcpConnection.abort]. */
    fun abort()
}
