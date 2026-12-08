@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.socket.sansio

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.PeerReason
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.Transport
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ConnectionFailureReason
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.SSLSocketException
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketConnectionException
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.allocate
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
 * Reads never time out (`config.readPolicy` is not used: a session's machine owns its deadlines). A dial that fails
 * answers `End.Failed.Link.Unreachable` or `.Refused`; a connection lost answers `End.Failed.Link.Lost`; the peer's
 * reset `End.ByPeer.Reset`. The link's codes are [Unit]: TCP carries none.
 */
@ExperimentalSansIoApi
fun ClientSocket.Companion.transport(
    port: Int,
    hostname: String,
    config: TransportConfig,
): Transport = SocketTransport(port, hostname, config)

private class SocketTransport(
    private val port: Int,
    private val hostname: String,
    private val config: TransportConfig,
) : Transport {
    override val clock: Clock get() = MonotonicClock

    override suspend fun run(session: Driven): End<*> {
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
                ReadResult.Reset -> return to.ended(End.ByPeer.Reset(Unit, PeerReason.None))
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
    override fun stop(code: ResetCode) = Unit

    override suspend fun abort(code: ResetCode) = stream.close()

    /** Ends a read in flight; the rest of a socket read not yet copied stays with the reader, for the collector. */
    override suspend fun close() = stream.close()
}

/** Why a link failed, as the socket reported it: [cause] is what was thrown. */
internal class Thrown(
    val cause: Throwable,
) : EndDetail {
    override fun toString(): String = "Thrown($cause)"
}

/** How a dial that threw [e] ended. */
internal fun dialEnd(e: Throwable): End<*> =
    when (e) {
        is SocketConnectionException.Refused -> End.Failed.Link.Refused(Thrown(e), PeerReason.None)
        // A certificate the platform does not trust is its own kind, so a caller can tell it from a handshake answered "no".
        is SSLSocketException ->
            if (e.reason == ConnectionFailureReason.TlsBadCertificate) {
                End.Failed.Link.Other(FailureKind.Untrusted, Thrown(e))
            } else {
                End.Failed.Link.Refused(Thrown(e), PeerReason.None)
            }
        // Unreachable: no route, no such host, no answer in time, or any other failure before the link was up.
        else -> End.Failed.Link.Unreachable(Thrown(e))
    }

/** How a link that threw [e] while open ended. */
internal fun linkEnd(e: Throwable): End<*> =
    when (e) {
        is SocketClosedException.ConnectionReset, is SocketClosedException.BrokenPipe ->
            End.ByPeer.Reset(Unit, PeerReason.None)
        else -> End.Failed.Link.Lost(Thrown(e))
    }
