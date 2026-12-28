@file:OptIn(ExperimentalSansIoApi::class, EngineApi::class, InternalSocketApi::class, InternalOutcomeApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.ByteLink
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.StreamsTransport
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * A sans-io [Transport] over this connection's streams: every [Transport.run] opens a bidirectional stream and pumps
 * the session over it until the stream ends. A reconnect opens the next stream on the same connection; once the
 * connection has ended, every run answers how it ended.
 *
 * ```
 * QuicConnection.connect(Quiche, host, port, Alpn("myproto")) {
 *     val closed = session.runOn(streamTransport())
 * }.orReturn { return it }
 * ```
 *
 * The link's codes are QUIC's own: a peer's RESET_STREAM ends it `End.PeerReset(code)`; a connection the peer
 * closed, with an application code or a transport error, ends it `End.PeerClosed(code, reason)`. The machine's `Mark.Finished` is our
 * FIN, `Want.stop(code)` is STOP_SENDING and `Next.abort(code)` resets both directions with `code`.
 *
 * A write that lends the machine its caller's buffer (an HTTP/2 answer over this transport) and then gives up comes back once the peer took
 * what was on its way, or the connection ended: the stream reads that buffer until then.
 */
@ExperimentalSansIoApi
fun QuicConnection.streamTransport(
    /** The clock the session's deadlines run on: the process's monotonic clock unless a simulation drives its own. */
    clock: Clock = MonotonicClock,
): Transport = QuicStreamTransport(this, clock)

private class QuicStreamTransport(
    private val connection: QuicConnection,
    clock: Clock,
) : StreamsTransport<QuicAppErrorCode, QuicStream>(connection, clock) {
    /** The connection's: its streams' bytes are made where its packets are. */
    override val memory: BufferFactory get() = connection.bufferFactory

    override fun codeOf(code: EndCode): QuicAppErrorCode = code.app()

    override fun failureOf(why: StreamOpen.NotOpened): Failure = why.asFailure(connection.handshake.applicationProtocol)

    /** A link inside the connection where it makes one: its calls change no threads and copy nothing twice. */
    override suspend fun onLink(
        stream: QuicStream,
        pump: suspend (ByteLink) -> End,
    ): End = if (stream is QuicLinkedStream) stream.onLink(pump) else super.onLink(stream, pump)

    override fun toString(): String = "QuicStreamTransport(${connection.identity})"
}

/** Why no stream was opened, as a failure of a run on a connection that agreed on [agreed]. */
internal fun StreamOpen.NotOpened.asFailure(agreed: ApplicationProtocol): Failure =
    when (this) {
        is StreamOpen.NotOpened.ConnectionEnded -> connectionEnd(agreed, end)
        StreamOpen.NotOpened.DeadlinePassed -> QuicStreamRefused(this)
        is StreamOpen.NotOpened.Intercepted -> failure
    }

/**
 * The connection a run is on ended in its handshake, as [end] says: no connection was made, and a later dial may make one. One whose server
 * was not trusted stays so: a run on this same connection is worth the slower pace only.
 */
@OptIn(ProtocolAuthor::class)
internal class QuicConnectionNeverMade(
    val end: End.Lost,
) : RefusedDial {
    override val kind: FailureKind get() = end.kind

    override fun toString(): String = "Failure/Quic/ConnectionNeverMade($end)"
}

/** No stream was opened, for [why]: a later run may open one. */
@OptIn(ProtocolAuthor::class)
internal class QuicStreamRefused(
    val why: StreamOpen.NotOpened,
) : Failure {
    override val kind: FailureKind get() = FailureKind.busy

    override fun toString(): String = "Failure/Quic/StreamRefused($why)"
}

/**
 * How a run on a connection that agreed on [agreed] ends when the connection ended with [end]: one that was never made may
 * be made by a later dial.
 */
internal fun connectionEnd(
    agreed: ApplicationProtocol,
    end: End,
): Failure =
    when (end) {
        is End.Lost ->
            when (end.why) {
                LossKind.HandshakeUnanswered, QuicLoss.AccessDenied, QuicLoss.ServerCertificateRefused,
                QuicLoss.EarlyDataRefused, QuicLoss.HandshakeSendRefused,
                -> QuicConnectionNeverMade(end)
                else -> end
            }
        else -> end
    }

/** The number [this] goes on the wire as; a link that ends without a code sends 0. */
internal fun EndCode.app(): QuicAppErrorCode =
    when (this) {
        EndCode.None -> QuicAppErrorCode(0)
        is WireCode -> QuicAppErrorCode(wire)
    }
