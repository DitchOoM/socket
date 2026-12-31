package com.ditchoom.tcp

import com.ditchoom.io.BidiStream
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.LinkLoss
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Value
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.Tls

/**
 * A TCP connection: one [BidiStream] of ordered bytes, plus the facts of the socket (ports, [tls], [stats]).
 *
 * It ends in one of two ways. [close] is graceful: what was written is delivered, our direction ends with a FIN, and the
 * peer's remaining bytes are drained until its end or the goodbye limit. [abort] is immediate: a reset (RST) that drops what
 * is unsent. [closeWrite] is only our FIN, with reads still open. TCP has no single-direction reset and no way to tell the
 * peer to stop sending, so there is no `reset` and no `stop` here (they exist only on [com.ditchoom.io.ResettableSendStream]
 * and [com.ditchoom.io.StoppableReceiveStream]), and the compiler refuses a call to either.
 *
 * A [TcpConnection] reads through [com.ditchoom.io.read] and [com.ditchoom.io.readEach], which lend the bytes, or a message with a decoder, and writes
 * through [com.ditchoom.io.ByteOut]'s `write { }` and `write(buffer)`: each call's bytes whole and at once, answered by an `Outcome`,
 * never by an exception for something the network did. Buffer allocation and read/write policy are injected once via
 * [TransportConfig] at [TcpClientConnection.open] time, not mutated on the socket.
 */
@OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class, ExperimentalIoApi::class)
@SubclassOptInRequired(InternalSocketApi::class)
interface TcpConnection : BidiStream {
    /**
     * Whether the connection is open, or how it ended, as far as this side knows now: a peer that went away without a word is found by a read or
     * a write, not by asking here, so before one of them this is [TcpConnectionLife.Open]. The peer's FIN ends only the peer's direction:
     * reads answer it, and the connection is open until this side closes it. Reads a few fields and never suspends; safe from any thread.
     */
    fun life(): TcpConnectionLife {
        val reads = scopedReads
        val seen = if (reads is ChunkedReads) reads.endSeen() else LinkLoss.NotSeen
        return when {
            seen is LinkLoss.Seen -> TcpConnectionLife.Ended(seen.end)
            isOpen -> TcpConnectionLife.Open
            else -> TcpConnectionLife.Ended(End.WeClosed(EndCode.None))
        }
    }

    /** Whether this side has its socket and did not close it: what [life] is made of beside what the reads saw. */
    @InternalSocketApi
    val isOpen: Boolean

    /** What the write verbs, and the pump of a machine, send through. */
    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ChunkedSends

    /**
     * Returns at once: the connection ends gracefully in the background (see [TcpConnection]), and nothing says when it is over; to wait for
     * the goodbye and read what did not arrive, call `close(within)`, and to cut it, [abort]. Idempotent.
     */
    suspend fun close()

    /** The local port this connection is bound to. */
    suspend fun localPort(): ConnectionPort

    /** The port of the peer. */
    suspend fun remotePort(): ConnectionPort

    /** The TLS this connection carries: [Tls.Negotiated] once a handshake completed, else [Tls.None]. */
    val tls: Tls

    /**
     * Cuts the connection now with a reset, where `close(within)` delivers. What is unsent is dropped (the peer sees the connection reset, not an end
     * of stream), a [close] still draining in the background ends, and every resource is freed. Reads and writes parked on the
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
    fun stats(): LinkStats = (scopedReads as? TcpReads)?.stats() ?: LinkStats.NotCounted

    companion object
}

/** Whether a TCP connection is open, or how it ended: the answer of [TcpConnection.life]. */
sealed interface TcpConnectionLife {
    data object Open : TcpConnectionLife

    /** Ended as [end] says; the first cause when there were several, so a reset that came before this side's close stays a reset. */
    @Value
    class Ended(
        val end: End,
    ) : TcpConnectionLife
}
