@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.PeerReason
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.Transport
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
 * The link's codes are QUIC's own: a peer's RESET_STREAM ends it `End.ByPeer.Reset(code: QuicAppErrorCode, …)`; a
 * connection the peer closed with an application code ends it `End.ByPeer.Finished(code: QuicAppErrorCode, reason, …)`,
 * with a transport error `End.ByPeer.Reset(error: QuicTransportError, reason)`. The machine's `Mark.Finished` is our
 * FIN, `Want.stop(code)` is STOP_SENDING and `Next.abort(code)` resets both directions with `code`.
 */
@ExperimentalSansIoApi
fun QuicConnection.streamTransport(): Transport = QuicStreamTransport(this)

private class QuicStreamTransport(
    private val connection: QuicConnection,
) : Transport {
    override val clock: Clock get() = MonotonicClock

    override suspend fun run(session: Driven): End<*> =
        connection.openStream().fold(
            { stream -> pumpSession(QuicStreamLink(stream), session, clock, Limits.Default, CHUNK_BYTES) },
            { why ->
                when (why) {
                    is StreamOpen.NotOpened.ConnectionEnded -> connectionEnd(why.end)
                    StreamOpen.NotOpened.DeadlinePassed -> End.Failed.Link.Unreachable(QuicStreamRefused(why))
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
                        is ScopedRead.End.PeerReset -> return to.ended(End.ByPeer.Reset(why.code, PeerReason.None))
                        is ScopedRead.End.ConnectionEnded -> return to.ended(connectionEnd(why.end))
                        // Reads never time out here; a read that says so is asked again.
                        ScopedRead.DeadlinePassed -> Unit
                        is ScopedRead.Broken -> return to.ended(End.Failed.Link.Lost(QuicReadBroken(why)))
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

    override fun stop(code: ResetCode) {
        if (mark(STOPPED)) stream.receive.stop(QuicAppErrorCode(code.raw))
    }

    override suspend fun abort(code: ResetCode) {
        val app = QuicAppErrorCode(code.raw)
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

/** A QUIC connection's end, carried as the detail of a link failure. */
internal class QuicEnded(
    val end: QuicConnectionEnd,
) : EndDetail {
    override fun toString(): String = "QuicEnded($end)"
}

/** A stream open that answered [why] instead of a stream. */
internal class QuicStreamRefused(
    val why: StreamOpen.NotOpened,
) : EndDetail {
    override fun toString(): String = "QuicStreamRefused($why)"
}

/** A stream write that answered [why]. */
internal class QuicWriteRefused(
    val why: StreamWrite.NotWritten,
) : EndDetail {
    override fun toString(): String = "QuicWriteRefused($why)"
}

/** A read that found the stream broken. */
internal class QuicReadBroken(
    val why: ScopedRead.Broken,
) : EndDetail {
    override fun toString(): String = "QuicReadBroken($why)"
}

/** How a stream link ends when its connection ended with [end]. */
internal fun connectionEnd(end: QuicConnectionEnd): End<*> =
    when (end) {
        is QuicConnectionEnd.ByASide.ByPeerApplication -> End.ByPeer.Finished(end.code, reasonOf(end.reason), Fields.Empty)
        is QuicConnectionEnd.ByASide.ByPeerTransport -> End.ByPeer.Reset(end.error, reasonOf(end.reason))
        is QuicConnectionEnd.ByASide.ByLocal -> End.ByUs.Reset(end.error)
        is QuicConnectionEnd.Refused -> End.Failed.Link.Refused(QuicEnded(end), PeerReason.None)
        is QuicConnectionEnd.TimedOut.Handshake -> End.Failed.Link.Unreachable(QuicEnded(end))
        else -> End.Failed.Link.Lost(QuicEnded(end))
    }

private fun writeEnd(why: StreamWrite.NotWritten): End<*> =
    when (why) {
        is Gone.PeerStopped -> End.ByPeer.Reset(why.code, PeerReason.None)
        is Gone.ConnectionEnded -> connectionEnd(why.end)
        else -> End.Failed.Link.Lost(QuicWriteRefused(why))
    }

private fun reasonOf(text: String): PeerReason = if (text.isEmpty()) PeerReason.None else PeerReason.Text(text.toReadBuffer())
