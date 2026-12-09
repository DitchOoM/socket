@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.socket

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
import com.ditchoom.socket.sansio.LinkReads
import com.ditchoom.socket.sansio.LinkWrites
import com.ditchoom.socket.sansio.MonotonicClock
import com.ditchoom.socket.sansio.PumpLink
import com.ditchoom.socket.sansio.pumpSession
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration

/**
 * A sans-io [Transport] over this platform's client socket: every [Transport.run] dials [host]:[port] with [config] (TLS
 * when [TransportConfig.withTls] set it) and pumps the session over the connection until it ends. TCP and TLS on every
 * platform (JVM and Android NIO, Apple Network.framework, Node `net`, Linux io_uring).
 *
 * ```
 * val session = Session(LineMachines(), Limits.Default, Reconnect.with(Reconnect.Exponential))
 * val closed = session.runOn(ClientSocket.transport("example.com", 7000, TransportConfig.Default))
 * ```
 *
 * While the session waits to dial again, the transport waits on [TransportConfig.redialHints]: the plan's backoff alone by
 * default; `socket-network`'s `TransportConfig.withNetworkMonitor()` dials at once when the network returns or changes.
 *
 * Reads never time out (`config.readPolicy` is not used: a session's machine owns its deadlines). A dial that fails
 * answers [Unreachable] or [Untrusted]; a connection lost answers `End.Lost`; the peer's
 * reset `End.PeerReset`; our own code throwing, `End.Threw`. The link's codes are [Unit]: TCP carries none.
 */
@ExperimentalSansIoApi
fun ClientSocket.Companion.transport(
    host: String,
    port: Int,
    config: TransportConfig,
): Transport = SocketTransport(host, port, config)

private class SocketTransport(
    private val hostname: String,
    private val port: Int,
    private val config: TransportConfig,
) : Transport {
    override val clock: Clock get() = MonotonicClock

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

    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ) = config.redialHints.idle(clock, until, redial, config.watch)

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

/**
 * Why a dial that threw [e] made no link. Only a socket's own failure (a [ConnectionFailure], or any other I/O failure,
 * [PlatformIOException]) is the network's; anything else thrown is a bug here: `End.Threw` holding it.
 */
internal fun dialEnd(e: Throwable): Failure =
    when {
        // A certificate that is not trusted is its own leaf: the one dial failure that is never worth another try.
        e is ServerCertificateRejectedException -> Untrusted(TrustFailure.Chain(e.rejection))
        e is CertificateHashPinningException -> Untrusted(TrustFailure.Pin(e.failure))
        e is SSLSocketException && e.reason == ConnectionFailureReason.TlsBadCertificate ->
            Untrusted(TrustFailure.Chain(ServerCertificateRejection.RejectedByVerifier(e.message.orEmpty())))
        e is ConnectionFailure -> Unreachable(e.reason)
        e is PlatformIOException -> Unreachable(ConnectionFailureReason.Unknown(e.toString()))
        else -> End.Threw(e)
    }

/**
 * How a link that threw [e] while open ended. Only an I/O failure ([PlatformIOException]) is the link's; anything else
 * thrown is a bug here: `End.Threw` holding it.
 */
internal fun linkEnd(e: Throwable): End =
    when (e) {
        is SocketClosedException.ConnectionReset, is SocketClosedException.BrokenPipe -> End.PeerReset(EndCode.None)
        is SocketClosedException.EndUnconfirmed -> End.Lost(LossKind.EndUnconfirmed)
        is PlatformIOException -> End.Lost(LossKind.Other)
        else -> End.Threw(e)
    }
