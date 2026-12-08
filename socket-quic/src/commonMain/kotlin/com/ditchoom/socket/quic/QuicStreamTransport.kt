@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.describe
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.asEnd
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.sansio.LinkReads
import com.ditchoom.socket.sansio.LinkWrites
import com.ditchoom.socket.sansio.MonotonicClock
import com.ditchoom.socket.sansio.PumpLink
import com.ditchoom.socket.sansio.pumpSession
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A sans-io [Transport] over this connection's streams: every [Transport.run] opens a bidirectional stream and pumps
 * the session over it until the stream ends. A reconnect opens the next stream on the same connection; once the
 * connection has ended, every run answers how it ended.
 *
 * ```
 * val connection = connectQuic(…).getOrElse { return }
 * val closed = session.runOn(connection.streamTransport())
 * ```
 *
 * The link's codes are QUIC's own: a peer's RESET_STREAM ends it `End.PeerReset(code)`; a connection the peer
 * closed, with an application code or a transport error, ends it `End.PeerClosed(code, reason)`. The machine's `Mark.Finished` is our
 * FIN, `Want.stop(code)` is STOP_SENDING and `Next.abort(code)` resets both directions with `code`.
 */
@ExperimentalSansIoApi
fun QuicConnection.streamTransport(): Transport = QuicStreamTransport(this)

private class QuicStreamTransport(
    private val connection: QuicConnection,
) : Transport {
    override val clock: Clock get() = MonotonicClock

    override suspend fun run(session: Driven): Failure =
        connection.openStream().fold(
            { stream -> pumpSession(QuicStreamLink(stream), session, clock, Limits.Default, CHUNK_BYTES) },
            { why ->
                when (why) {
                    is StreamOpen.NotOpened.ConnectionEnded -> connectionEnd(why.end)
                    StreamOpen.NotOpened.DeadlinePassed -> QuicStreamRefused(why)
                }
            },
        )

    override fun toString(): String = "QuicStreamTransport(${connection.identity})"

    private companion object {
        const val CHUNK_BYTES = 16 * 1024
    }
}

/** A [PumpLink] over one bidirectional QUIC stream. */
internal class QuicStreamLink(
    private val stream: QuicStream,
) : PumpLink {
    override val info: LinkInfo get() = LinkInfo.ByteStream

    /** Which directions this side has ended: bits [SENT] (FIN or reset) and [STOPPED] (STOP_SENDING or read to its end). */
    private val ended = AtomicInt(0)

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        while (true) {
            val read =
                try {
                    stream.receive.readKeeping(ReadPolicy.UntilClosed) { bytes ->
                        val n = minOf(bytes.remaining(), into.remaining())
                        val limit = bytes.limit()
                        bytes.setLimit(bytes.position() + n)
                        into.write(bytes)
                        bytes.setLimit(limit)
                        n
                    }
                } catch (e: QuicStreamClosedException) {
                    // We stopped reading while this read waited: nothing more comes.
                    return to.finished()
                }
            read.fold(
                { return to.bytes(it) },
                { why ->
                    when (why) {
                        ScopedRead.End.PeerFinished -> {
                            mark(STOPPED)
                            return to.finished()
                        }
                        is ScopedRead.End.PeerReset -> return to.ended(End.PeerReset(RawCode(why.code.value)))
                        is ScopedRead.End.ConnectionEnded -> return to.ended(connectionEnd(why.end).asEnd())
                        // Reads never time out here; a read that says so is asked again.
                        ScopedRead.DeadlinePassed -> Unit
                        is ScopedRead.Broken -> return to.ended(End.Lost(LossKind.Other))
                    }
                },
            )
        }
    }

    override suspend fun write(
        segments: List<ReadBuffer>,
        to: LinkWrites,
    ) {
        for (i in segments.indices) {
            val wrote = stream.send.write(segments[i], SendEnd.More, WritePolicy.UntilClosed)
            if (wrote != StreamWrite.Written) return to.ended(writeEnd(wrote as StreamWrite.NotWritten))
        }
        to.written()
    }

    override suspend fun finish(to: LinkWrites) {
        val wrote = stream.send.finish()
        mark(SENT)
        if (wrote == StreamWrite.Written) to.written() else to.ended(writeEnd(wrote as StreamWrite.NotWritten))
    }

    override fun stop(code: EndCode) {
        if (mark(STOPPED)) stream.receive.stop(code.app())
    }

    override suspend fun abort(code: EndCode) {
        val app = code.app()
        if (mark(SENT)) stream.send.reset(app)
        if (mark(STOPPED)) stream.receive.stop(app)
    }

    /** A direction still open when the link ends is reset (sending) and stopped (receiving), as an abandoned stream is. */
    override suspend fun close() {
        if (mark(SENT)) stream.send.reset(LEFT_OPEN)
        if (mark(STOPPED)) stream.receive.stop(LEFT_OPEN)
    }

    /** Marks [bit] ended; true for the call that marked it first. */
    private fun mark(bit: Int): Boolean {
        while (true) {
            val now = ended.load()
            if (now and bit != 0) return false
            if (ended.compareAndSet(now, now or bit)) return true
        }
    }

    private companion object {
        const val SENT = 1
        const val STOPPED = 2
        val LEFT_OPEN = QuicAppErrorCode(0)
    }
}

/** No stream was opened, for [why]: a later run may open one. */
internal class QuicStreamRefused(
    val why: StreamOpen.NotOpened,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/Quic/StreamRefused($why)"
}

/** The connection was never made, for [end]: a later dial may make one. */
internal class QuicNotConnected(
    val end: QuicConnectionEnd,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/Quic/NotConnected($end)"
}

/** The transport error a side closed the connection with. */
internal class QuicErrorCode(
    val error: QuicError,
) : WireCode {
    override val wire: Long get() = error.code
    override val name: String get() = error.describe()

    override fun toString(): String = describe()
}

/** How a stream link ends when its connection ended with [end]. */
internal fun connectionEnd(end: QuicConnectionEnd): Failure =
    when (end) {
        is QuicConnectionEnd.ByASide.ByPeerApplication -> End.PeerClosed(RawCode(end.code.value), PeerReason.of(end.reason))
        is QuicConnectionEnd.ByASide.ByPeerTransport -> End.PeerClosed(QuicErrorCode(end.error), PeerReason.of(end.reason))
        is QuicConnectionEnd.ByASide.ByLocal -> End.WeReset(QuicErrorCode(end.error))
        is QuicConnectionEnd.Refused, is QuicConnectionEnd.TimedOut.Handshake -> QuicNotConnected(end)
        is QuicConnectionEnd.TimedOut.Idle -> End.Lost(LossKind.IdleTimeout)
        is QuicConnectionEnd.Network -> End.Lost(LossKind.NetworkGone)
        else -> End.Lost(LossKind.Other)
    }

private fun writeEnd(why: StreamWrite.NotWritten): End =
    when (why) {
        is Gone.PeerStopped -> End.PeerReset(RawCode(why.code.value))
        is Gone.ConnectionEnded -> connectionEnd(why.end).asEnd()
        else -> End.Lost(LossKind.Other)
    }

/** The number [this] goes on the wire as; a link that ends without a code sends 0. */
private fun EndCode.app(): QuicAppErrorCode =
    when (this) {
        EndCode.None -> QuicAppErrorCode(0)
        is WireCode -> QuicAppErrorCode(wire)
    }
