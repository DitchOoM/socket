@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.BidiStream
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.ChunkedSends
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.LinkLoss
import com.ditchoom.io.ScopedReads
import com.ditchoom.outcome.CloseWriteFailed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.Tls
import kotlin.concurrent.Volatile
import kotlin.time.Duration

/**
 * A TCP connection: one [BidiStream] of ordered bytes, plus the facts of the socket ([ends], [tls], [stats]). A class of ours: the rules
 * of a connection live here once, whatever engine moves the bytes under it (ours, or an outsider's [com.ditchoom.io.ByteLink]), and an
 * engine that grows a function breaks nobody. A connection that is not open yet is no connection: a dial answers one only when it is open,
 * so [ends] and [tls] are known from the first call.
 *
 * It ends in one of two ways. `close(within)` is graceful: it waits, up to [within], until what was written is delivered, our direction ends with a FIN, and the
 * peer's remaining bytes are drained until its end or the goodbye limit. [abort] is immediate: a reset (RST) that drops what
 * is unsent. [closeWrite] is only our FIN, with reads still open. TCP has no single-direction reset and no way to tell the
 * peer to stop sending, so there is no `reset` and no `stop` here (they exist only on [com.ditchoom.io.ResettableSendStream]
 * and [com.ditchoom.io.StoppableReceiveStream]), and the compiler refuses a call to either.
 *
 * A [TcpConnection] reads through [com.ditchoom.io.read] and [com.ditchoom.io.readEach], which lend the bytes, or a message with a decoder, and writes
 * through [com.ditchoom.io.ByteOut]'s `write { }` and `write(buffer)`: each call's bytes whole and at once, answered by an `Outcome`,
 * never by an exception for something the network did. Buffer allocation and read/write policy are injected once via
 * [TransportConfig] when the connection is dialled or bound, not mutated on the socket.
 */
@OptIn(ExperimentalIoApi::class)
class TcpConnection internal constructor(
    /** The engine under this connection. */
    @property:InternalSocketApi val engine: TcpEngine,
    /** The ports of both sides, as the system told them when the connection was made. */
    val ends: ConnectionEnds,
    /** The TLS this connection carries: [Tls.Negotiated] once a handshake completed, else [Tls.None]. Known when the connection is made. */
    val tls: Tls,
) : BidiStream {
    final override val readPolicy: com.ditchoom.io.Deadline = engine.readPolicy
    final override val writePolicy: com.ditchoom.io.Deadline = engine.writePolicy
    final override val maxFrameBytes: com.ditchoom.buffer.ByteCount get() = engine.maxFrameBytes

    /** What the read verbs are inlined over: the engine's own part, taken once, so a read goes straight to it. */
    @com.ditchoom.io.InternalIoApi
    final override val scopedReads: ScopedReads = engine.scopedReads

    /** What the write verbs, and the pump of a machine, send through: the engine's own part, taken once. */
    @com.ditchoom.io.InternalIoApi
    final override val scopedSends: ChunkedSends = engine.scopedSends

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
            engine.isOpen -> TcpConnectionLife.Open
            else -> TcpConnectionLife.Ended(End.WeClosed(EndCode.None))
        }
    }

    override suspend fun closeWrite(): Outcome<Unit, CloseWriteFailed> = engine.closeWrite()

    /** Who ends this connection and answers for how it went: its owner's, or one made at the first close of a connection no owner holds. */
    @Volatile
    private var closer: OwnedTcp? = null

    /** This connection's owner takes it on, or the first close makes one. Set once. */
    internal fun closedBy(owned: OwnedTcp) {
        closer = owned
    }

    private fun closerOf(): OwnedTcp {
        closer?.let { return it }
        val reads = scopedReads as? TcpReads
        val made = OwnedTcp(this, reads, reads?.clock ?: TransportConfig.Default.clocks.monotonic, linkName(), OnThrow.Cut, NoDrain)
        // Two first calls on two threads at the same instant may each make one; both end through the connection's own end, so both still answer.
        closer?.let { return it }
        closer = made
        reads?.onEnded { made.ended(it) }
        return made
    }

    /**
     * Ends the connection gracefully and waits for it, at most [within]: returns when every byte written has left (our direction
     * ended with a FIN, and under TLS the `close_notify` went) or when the connection is over, whichever comes first, and
     * says which in the [ShutdownReport]: [ShutdownReport.Clean.Confirmed] only when the engine saw everything arrive (its
     * [TcpEngine.arrivalAtClose] is `All`: the kernel's or Network.framework's acknowledgement counter, read after the goodbye); where the
     * engine cannot tell (JVM, Android and Node see no acknowledgement counter; an Apple or Linux close whose counter can no longer be read)
     * it is [ShutdownReport.Clean.HandedOver] of one, never Confirmed; and what is known to be missing is `Incomplete`. A peer that reset the connection, or a
     * connection that broke, while the close waits ends it with `Incomplete` and [com.ditchoom.sansio.UnfinishedWhy.PeerGone] carrying
     * the end, also when nothing of ours was left to send. The peer's remaining bytes are read and dropped after the FIN in the background, until the peer's end or
     * the goodbye's limit: a reset found only there comes after this call returned and is no part of its report. What is undelivered when [within] passes is cut with a reset, as [abort] cuts,
     * and stands in the report.
     *
     * [Duration.INFINITE] sets no limit, no timer is armed: a peer that is alive but does not read can hold the call for as long as it
     * likes, because the send buffers stay full and nothing is delivered. The way out is a finite [within], cancelling the coroutine that
     * waits (the goodbye then finishes in the background, within the connection's own limits, and nothing leaks), or [abort], which ends
     * the wait at once: the call then reports that it was cut. A [within] of zero or less cuts now, exactly as [abort] does, and
     * reports that without waiting. A second call while one waits gets the same report. A connection a `connectTcp { }` block ends, a
     * cancelled block and a server's stop end gracefully within [com.ditchoom.transport.Shutdown.DEFAULT_WITHIN].
     *
     * A program that ends right after a close must wait for it: a connect block that returned, or a cancelled wait, goes on in the
     * background, and what is still in the process when it exits is lost.
     */
    suspend fun close(within: Duration): ShutdownReport =
        closerOf().closeAlone(if (within <= Duration.ZERO) Shutdown.Immediate else Shutdown.Graceful(within))

    /**
     * Cuts the connection now with a reset, where [close] delivers. What is unsent is dropped (the peer sees the connection reset, not an end
     * of stream), a [close] that waits ends at once and reports that it was cut, and every resource is freed. Reads and writes parked on the
     * socket fail with the closed error a close gives them. Never suspends and is safe from any thread, so a cancelled or
     * failing caller can call it; calling it again, or after [close], is harmless. Costs a read or a write nothing: it only
     * works when it is called. On a transport that runs on a loop the reset is a command the loop runs on its next turn.
     */
    fun abort() {
        closer?.aborting()
        engine.abort()
    }

    /** The goodbye asked for and not waited for: as a block's end, a cancelled block and a server's stop end a connection. */
    internal suspend fun closeInBackground() = closerOf().askClose(CloseAsker.App)

    /**
     * The bytes and operations this connection counted, read now: [LinkStats.Counted] while an observer watches it (the same
     * counts its [com.ditchoom.transport.Ended] carries, final once it ended), else [LinkStats.NotCounted]. Reads a few counters, allocates one small
     * value, never suspends; safe from any thread, including a main thread. Kernel-side figures are not part of it.
     */
    fun stats(): LinkStats = (scopedReads as? TcpReads)?.stats() ?: LinkStats.NotCounted

    override fun toString(): String = "TcpConnection($ends, $tls)"

    companion object
}

/**
 * A [TcpConnection] over [engine] whose ends and TLS are those the caller knows: for an engine of a test, or of a network made in another
 * module. An engine of ours opens through its dial, which reads them from the engine.
 */
@InternalSocketApi
fun TcpEngine.asConnection(
    ends: ConnectionEnds,
    tls: Tls,
): TcpConnection = TcpConnection(this, ends, tls)

/** A [TcpConnection] over this engine, which is open: its ends and its TLS are what the engine says now. */
internal suspend fun TcpEngine.asConnection(): TcpConnection = TcpConnection(this, ConnectionEnds(localPort(), remotePort()), tls)

/** Whether a TCP connection is open, or how it ended: the answer of [TcpConnection.life]. */
sealed interface TcpConnectionLife {
    data object Open : TcpConnectionLife

    /** Ended as [end] says; the first cause when there were several, so a reset that came before this side's close stays a reset. */
    @Value
    class Ended(
        val end: End,
    ) : TcpConnectionLife
}
