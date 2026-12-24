@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ByteLink
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.Portion
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.dialUnlessAbandoned
import com.ditchoom.io.drive
import com.ditchoom.io.read
import com.ditchoom.io.sleepUntilOrRung
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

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
 */
@ExperimentalSansIoApi
fun QuicConnection.streamTransport(
    /** The clock the session's deadlines run on: the process's monotonic clock unless a simulation drives its own. */
    clock: Clock = MonotonicClock,
): Transport = QuicStreamTransport(this, clock)

private class QuicStreamTransport(
    private val connection: QuicConnection,
    override val clock: Clock,
) : Transport {
    /** The connection's: its streams' bytes are made where its packets are. */
    override val memory: BufferFactory get() = connection.bufferFactory

    override suspend fun run(session: Driven): Failure {
        val dialed =
            session.dialUnlessAbandoned<Outcome<QuicStream>>(Outcome.failed(End.WeFinished)) {
                when (val opened = connection.open()) {
                    is StreamOpen.Opened -> Outcome.ok(opened.stream)
                    is StreamOpen.NotOpened -> Outcome.failed(opened.asFailure(connection.handshake.applicationProtocol))
                }
            }
        val stream = dialed.getOrElse { return it }
        return if (stream is QuicLinkedStream) {
            stream.onLink { link -> pump(link, session) }
        } else {
            pump(QuicStreamLink(stream), session)
        }
    }

    private suspend fun pump(
        link: ByteLink,
        session: Driven,
    ): End = drive(link, session, clock, Limits.Default, CHUNK_BYTES.bytes, memory)

    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ) = clock.sleepUntilOrRung(until, redial)

    override fun toString(): String = "QuicStreamTransport(${connection.identity})"

    private companion object {
        const val CHUNK_BYTES = 16 * 1024
    }
}

/** A [ByteLink] over the calls of a bidirectional stream whose connection makes no link of its own ([QuicLinkedStream]). */
internal class QuicStreamLink(
    private val stream: QuicStream,
) : ByteLink {
    override val info: LinkInfo get() = LinkInfo.ByteStream

    /** Which directions this side has ended: bits [SENT] (FIN or reset) and [STOPPED] (STOP_SENDING or read to its end). */
    private val ended = AtomicInt(0)

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        while (true) {
            stream.receive.read(Deadline.UntilClosed) { readInto(into) }.fold(
                { return to.bytes(it) },
                { why ->
                    when (why) {
                        End.PeerFinished -> {
                            mark(STOPPED)
                            return to.finished()
                        }
                        // We stopped reading while this read waited: nothing more comes.
                        is End.WeReset -> return to.finished()
                        is End -> return to.ended(why)
                        // Reads never time out here; a read that says so is asked again.
                        is Unavailable, is Rejected -> Unit
                    }
                },
            )
        }
    }

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) {
        val segments = portion.segments
        for (i in segments.indices) {
            stream.send.write(segments[i], Deadline.UntilClosed).orReturn { return to.ended(it.asEnd()) }
        }
        to.written()
    }

    override suspend fun finish(to: LinkWrites) {
        val finished = stream.send.closeWrite()
        mark(SENT)
        finished.fold({ to.written() }, { to.ended(it.asEnd()) })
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
internal class QuicConnectionNeverMade(
    val end: End.Lost,
) : Unavailable,
    FailureFacts {
    override val state: FailureFacts.State get() = FailureFacts.State.NeverOpened
    override val cause: FailureFacts.Cause
        get() =
            when (end.why) {
                QuicLoss.ServerCertificateRefused -> FailureFacts.Cause.Trust
                QuicLoss.AccessDenied -> FailureFacts.Cause.Local
                QuicLoss.EarlyDataRefused -> FailureFacts.Cause.Peer
                LossKind.HandshakeUnanswered -> FailureFacts.Cause.Time
                else -> FailureFacts.Cause.Network
            }
    override val retry: FailureFacts.Retry
        get() = if (end.why == QuicLoss.ServerCertificateRefused) FailureFacts.Retry.NotAsIs else FailureFacts.Retry.Transient

    override fun toString(): String = "Failure/Unavailable/Quic/ConnectionNeverMade($end)"
}

/** No stream was opened, for [why]: a later run may open one. */
internal class QuicStreamRefused(
    val why: StreamOpen.NotOpened,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/Quic/StreamRefused($why)"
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
private fun EndCode.app(): QuicAppErrorCode =
    when (this) {
        EndCode.None -> QuicAppErrorCode(0)
        is WireCode -> QuicAppErrorCode(wire)
    }
