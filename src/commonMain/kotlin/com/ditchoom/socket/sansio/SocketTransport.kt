@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.socket.sansio

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ConnectionFailure
import com.ditchoom.socket.ConnectionFailureReason
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.SSLSocketException
import com.ditchoom.socket.ServerCertificateRejectedException
import com.ditchoom.socket.ServerCertificateRejection
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.Unreachable
import com.ditchoom.socket.Untrusted
import com.ditchoom.socket.allocate
import com.ditchoom.socket.shared
import com.ditchoom.socket.shutdownWrite
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration

/**
 * A sans-io [Transport] over this platform's client socket: every [Transport.run] dials [hostname]:[port] with
 * [config] (TLS when the deprecated `config.tls` is set) and pumps the session over the connection until it ends. TCP and TLS on
 * every platform (JVM and Android NIO, Apple Network.framework, Node `net`, Linux io_uring).
 *
 * ```
 * val session = Session(LineMachines(), Limits.Default, Reconnect.with(Reconnect.Exponential))
 * val closed = session.runOn(ClientSocket.transport(7000, "example.com", TransportConfig()))
 * ```
 *
 * While the session waits to dial again, the transport feeds it what the process-shared [NetworkMonitor] says: the
 * network worth trying or another network means dial now (paced; see `Reconnect.withHintPace`), no network means the
 * slow offline pace. The monitor starts at the first wait, not before. [network] chooses another (a test's, or
 * `{ NetworkMonitor.AlwaysAvailable }` to opt out); one that cannot be had means a plain backoff.
 *
 * Reads never time out (`config.readPolicy` is not used: a session's machine owns its deadlines). A dial that fails
 * answers [Unreachable] or [Untrusted]; a connection lost answers `End.Lost`; the peer's
 * reset `End.ByPeer.Reset`. The link's codes are [Unit]: TCP carries none.
 */
@ExperimentalSansIoApi
fun ClientSocket.Companion.transport(
    port: Int,
    hostname: String,
    config: TransportConfig,
    network: suspend () -> NetworkMonitor = { NetworkMonitor.shared() },
): Transport = SocketTransport(port, hostname, config, NetworkRedial(network))

private class SocketTransport(
    private val port: Int,
    private val hostname: String,
    private val config: TransportConfig,
    private val redials: NetworkRedial,
) : Transport {
    override val clock: Clock get() = MonotonicClock

    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ): Unit = redials.idle(clock, until, redial)

    override suspend fun run(session: Driven): Failure {
        val socket = ClientSocket.allocate(config)
        try {
            socket.open(port, hostname)
        } catch (e: CancellationException) {
            socket.close()
            throw e
        } catch (e: Throwable) {
            socket.close()
            return dialEnd(e)
        }
        return pumpSession(ByteStreamLink(socket), session, clock, config.sessionLimits(), config.io.readBufferSize)
    }

    override fun toString(): String = "SocketTransport($hostname:$port)"
}

/** The session bounds a socket's pump keeps: the defaults, holding at most [TransportConfig.heldBytes] read. */
@ExperimentalSansIoApi
internal fun TransportConfig.sessionLimits(): Limits = Limits.Default.withMaxHeldBytes(heldBytes)

/**
 * A [PumpLink] over a [ClientSocket]: what every socket's `read` hands back is copied into the pump's chunk
 * and returned to the socket's pool at once; a read larger than the chunk's room is kept here for the next one.
 */
internal class ByteStreamLink(
    private val stream: ClientSocket,
) : PumpLink {
    override val info: LinkInfo get() = LinkInfo.ByteStream

    /** The rest of the stream's last read, not yet copied. Read and written only by the reading coroutine. */
    private var pending: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        if (!pending.hasRemaining()) {
            val read =
                try {
                    @Suppress("DEPRECATION")
                    stream.read(Duration.INFINITE)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    to.ended(linkEnd(e))
                    return
                }
            when (read) {
                is ReadResult.Data -> pending = read.buffer
                ReadResult.End -> return to.finished()
                ReadResult.Reset -> return to.ended(End.PeerReset(EndCode.None))
            }
        }
        val source = pending
        val n = minOf(source.remaining(), into.remaining())
        val limit = source.limit()
        source.setLimit(source.position() + n)
        into.write(source)
        source.setLimit(limit)
        if (!source.hasRemaining()) {
            source.freeIfNeeded()
            pending = ReadBuffer.EMPTY_BUFFER
        }
        to.bytes(n)
    }

    override suspend fun write(
        segments: List<ReadBuffer>,
        to: LinkWrites,
    ) {
        try {
            stream.writeGathered(segments, Duration.INFINITE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return to.ended(linkEnd(e))
        }
        to.written()
    }

    /**
     * Ends our direction (a FIN; close_notify first under TLS) while reads go on. A socket this library did not make
     * cannot: its direction ends when the whole link does.
     */
    override suspend fun finish(to: LinkWrites) {
        try {
            stream.shutdownWrite()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return to.ended(linkEnd(e))
        }
        to.written()
    }

    /** TCP cannot tell the peer to stop sending: what arrives after is read and dropped. */
    override fun stop(code: EndCode) = Unit

    override suspend fun abort(code: EndCode) = stream.close()

    /** Ends a read in flight; the rest of a socket read not yet copied stays with the reader, for the collector. */
    override suspend fun close() = stream.close()
}

/** Why a dial that threw [e] made no link. */
internal fun dialEnd(e: Throwable): Failure =
    when {
        // A certificate that is not trusted is its own leaf: the one dial failure that is never worth another try.
        e is ServerCertificateRejectedException -> Untrusted(e.rejection)
        e is SSLSocketException && e.reason == ConnectionFailureReason.TlsBadCertificate ->
            Untrusted(ServerCertificateRejection.RejectedByVerifier(e.message.orEmpty()))
        e is ConnectionFailure -> Unreachable(e.reason)
        else -> Unreachable(ConnectionFailureReason.Unknown(e.toString()))
    }

/** How a link that threw [e] while open ended. */
internal fun linkEnd(e: Throwable): End =
    when (e) {
        is SocketClosedException.ConnectionReset, is SocketClosedException.BrokenPipe -> End.PeerReset(EndCode.None)
        is SocketClosedException.EndUnconfirmed -> End.Lost(LossKind.EndUnconfirmed)
        else -> End.Lost(LossKind.Other)
    }
