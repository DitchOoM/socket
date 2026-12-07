@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.nio

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.loop.ChannelLoopGroup
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.Readiness
import com.ditchoom.socket.loop.edge.ReadinessSeat
import com.ditchoom.socket.nio.seat.SeatServerToClientSocket
import com.ditchoom.socket.nio.util.aClose
import com.ditchoom.socket.nio2.util.bindEphemeralServerChannel
import com.ditchoom.socket.offTheAndroidMainThread
import com.ditchoom.socket.wrapJvmException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.nio.channels.ClosedChannelException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * A listener on plain NIO whose accepted connections are seated on the shared owned loops: an accept with nothing
 * queued waits on the listener's seat, and every read and write of an accepted connection runs on its [TcpSeat][
 * com.ditchoom.socket.nio.seat.TcpSeat], so no thread is parked in `accept()` or in a read. It is what
 * `ServerSocket.allocate` returns with the owned-loop transport, or where NIO2 is missing unless `useNioBlocking` is
 * set. Binds through `socket().bind(…)` because `ServerSocketChannel.bind(…)` needs API 24.
 */
class SelectorServerSocket(
    private val config: TransportConfig = TransportConfig(),
) : ServerSocket {
    private sealed interface Listener {
        data object Unbound : Listener

        /** A listening [channel] whose accepts wait on [seat]. */
        class Bound(
            val channel: ServerSocketChannel,
            val seat: ReadinessSeat,
        ) : Listener {
            /** The seat is closed once, whichever of close() and a cancelled collector comes first. */
            val closing = AtomicReference(Closing.Open)
        }
    }

    private enum class Closing { Open, Closed }

    /** What one `accept()` found. */
    private sealed interface Accepted {
        data object NoneQueued : Accepted

        class Connection(
            val channel: SocketChannel,
        ) : Accepted
    }

    private val listener = AtomicReference<Listener>(Listener.Unbound)

    override fun port() =
        when (val l = listener.get()) {
            Listener.Unbound -> -1
            is Listener.Bound ->
                l.channel
                    .socket()
                    .localPort
                    .takeIf { it > 0 } ?: -1
        }

    override fun isListening() =
        when (val l = listener.get()) {
            Listener.Unbound -> false
            is Listener.Bound -> l.channel.isOpen
        }

    override suspend fun bind(
        port: Int,
        host: String?,
        backlog: Int,
    ): Flow<ClientSocket> {
        // A named port binds host (default localhost), an unnamed one an ephemeral port on every interface that IPv4
        // loopback clients reach (see bindEphemeralServerChannel).
        val server =
            withContext(Dispatchers.IO) {
                val channel =
                    try {
                        if (port >
                            0
                        ) {
                            bindNamed(InetSocketAddress(host ?: "localhost", port), backlog)
                        } else {
                            bindEphemeralServerChannel(backlog)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        throw wrapJvmException(e, host, port)
                    }
                try {
                    channel.configureBlocking(false)
                    channel
                } catch (e: Throwable) {
                    channel.closeQuietly()
                    throw wrapJvmException(e, host, port)
                }
            }
        // A loop that dies under the listener closes it, which ends the flow.
        val bound = Listener.Bound(server, ReadinessSeat(server, ChannelLoopGroup.shared.next()) { server.closeQuietly() })
        listener.set(bound)
        return flow {
            while (isListening()) {
                val connection =
                    try {
                        acceptOrWait(bound)
                    } catch (e: ClosedChannelException) {
                        break
                    } catch (e: SocketClosedException) {
                        // A close() ends the flow; a collector cancelled from outside ends it as it always has.
                        currentCoroutineContext().ensureActive()
                        break
                    } catch (e: CancellationException) {
                        // A cancelled collector closes the listener; its key is dropped too, or the port stays open.
                        withContext(NonCancellable) { closeBound(bound) }
                        throw e
                    }
                when (connection) {
                    Accepted.NoneQueued -> continue
                    is Accepted.Connection -> emit(handOver(connection.channel))
                }
            }
        }
    }

    private suspend fun acceptOrWait(bound: Listener.Bound): Accepted {
        val server = bound.channel
        val accepted =
            offTheAndroidMainThread(onAbandoned = { if (it is Accepted.Connection) it.channel.closeQuietly() }) {
                server.accept()?.let { Accepted.Connection(it) } ?: Accepted.NoneQueued
            }
        when (accepted) {
            Accepted.NoneQueued ->
                when (bound.seat.awaitIncoming()) {
                    Readiness.Ready -> Unit
                    Readiness.Closed -> throw SocketClosedException.General("The listener closed while waiting to accept")
                }
            is Accepted.Connection -> Unit
        }
        return accepted
    }

    /** Seats the accepted channel on a shared loop; a connection that cannot reach the collector is closed. */
    private suspend fun handOver(channel: SocketChannel): ClientSocket =
        try {
            currentCoroutineContext().ensureActive()
            offTheAndroidMainThread(onAbandoned = { channel.closeQuietly() }) { SeatServerToClientSocket(channel, config) }
        } catch (t: Throwable) {
            channel.closeQuietly()
            throw t
        }

    override suspend fun close() {
        when (val l = listener.get()) {
            Listener.Unbound -> Unit
            is Listener.Bound -> closeBound(l)
        }
    }

    /** Waits end, the loop lets go of the listener's key, and the channel closes. Idempotent. */
    private suspend fun closeBound(bound: Listener.Bound) {
        if (bound.closing.compareAndSet(Closing.Open, Closing.Closed)) bound.seat.close()
        offTheAndroidMainThread { bound.channel.aClose() }
    }

    private fun bindNamed(
        address: InetSocketAddress,
        backlog: Int,
    ): ServerSocketChannel {
        val channel = ServerSocketChannel.open()
        try {
            channel.socket().bind(address, backlog)
            return channel
        } catch (e: Throwable) {
            channel.closeQuietly()
            throw e
        }
    }

    private fun SocketChannel.closeQuietly() {
        try {
            close()
        } catch (_: Throwable) {
        }
    }

    private fun ServerSocketChannel.closeQuietly() {
        try {
            close()
        } catch (_: Throwable) {
        }
    }
}
