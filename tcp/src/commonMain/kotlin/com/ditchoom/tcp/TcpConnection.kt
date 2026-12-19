package com.ditchoom.tcp

import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketReads
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.Tls

/**
 * A client socket that can connect to a remote server.
 *
 * A [TcpConnection] reads through [read], [readEach], [receive] and [receiveEach], which lend the bytes, and
 * writes through [com.ditchoom.io.ByteSink]. Buffer allocation and read/write policy are injected once via [TransportConfig]
 * at [TcpClientConnection.open] time, not mutated on the socket.
 */
@OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)
interface TcpConnection :
    SocketController,
    ByteIn,
    ByteOut {
    /** The TLS this connection carries: [Tls.Negotiated] once a handshake completed, else [Tls.None]. */
    val tls: Tls

    /**
     * Ends the connection now with a reset: what is unsent is dropped (the peer sees the connection reset, not an end of
     * stream), a [close] still draining in the background ends, and every resource is freed. Reads and writes parked on the
     * socket fail with the closed error a [close] gives them. Never suspends and is safe from any thread, so a cancelled or
     * failing caller can call it; calling it again, or after [close], is harmless. Costs a read or a write nothing: it only
     * works when it is called. On a transport that runs on a loop the reset is a command the loop runs on its next turn.
     */
    fun abort()

    /**
     * The bytes and operations this connection counted, read now: [LinkStats.Counted] while an observer watches it (the same
     * counts its [Ended] carries, final once it ended), else [LinkStats.NotCounted]. Reads a few counters, allocates one small
     * value, never suspends; safe from any thread, including a main thread. Kernel-side figures are not part of it.
     */
    fun stats(): LinkStats = (scopedReads as? SocketReads)?.stats() ?: LinkStats.NotCounted

    companion object
}
