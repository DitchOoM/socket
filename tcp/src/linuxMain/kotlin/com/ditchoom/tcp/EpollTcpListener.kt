@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelLoopGroup
import com.ditchoom.io.loop.LastWord
import com.ditchoom.io.loop.Ops
import com.ditchoom.io.loop.Readiness
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.edge.ReadinessSeat
import com.ditchoom.io.loop.edge.closedErrno
import com.ditchoom.tcp.internal.seat.notSeated
import com.ditchoom.tcp.seat.ditchoom_seat_accept
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.Flow
import platform.posix.EAGAIN
import platform.posix.EBADF
import kotlin.concurrent.AtomicReference

/**
 * A listener on the owned loops: `accept4` on the collector's thread until the queue is empty, then a wait on the listener's seat. It lives
 * on one loop; the connections it accepts go round all of them.
 */
internal class EpollTcpListener(
    config: TcpConfig,
    openTls: (TlsServerConfig) -> LinuxServerTls = LinuxServerTls::of,
) : PlatformTcpListener,
    TlsTerminatingServer {
    private val accepting = LinuxAccepting(config, EpollListenerEngine(), openTls)

    override suspend fun bind(
        at: BindTo,
        backlog: Backlog,
    ): Flow<TcpConnection> = accepting.bind(at, backlog)

    override fun isListening(): Boolean = accepting.isListening()

    override fun port(): Port = accepting.port()

    override suspend fun close() = accepting.close()
}

/** The listener's socket and the connections it accepts, on [loops]. */
internal class EpollListenerEngine(
    private val loops: ChannelLoopGroup = ChannelLoopGroup.shared,
) : ListenerEngine {
    private sealed interface Socket {
        data object Unbound : Socket

        /** The listening [descriptor], whose accepts wait on [seat]. */
        class Bound(
            fd: Int,
            loop: ChannelLoop,
        ) : Socket {
            val descriptor = SeatedDescriptor(fd)

            // A loop that dies under the listener closes it, which ends its accepts.
            val seat =
                ReadinessSeat(descriptor.ref, Ops.ACCEPT, loop, offTheLoop = descriptor::leave) { descriptor.shut(LastWord.End) }

            fun close() {
                descriptor.shut(LastWord.End)
                seat.close()
            }
        }

        data object Closed : Socket
    }

    private val socket = AtomicReference<Socket>(Socket.Unbound)

    override fun adopt(fd: Int) {
        // No loop to accept on: nobody has the descriptor yet, so it is closed here.
        val loop = orClosed(fd) { loops.next { none -> throw notSeated(none, notDialing("listen")) } }
        val bound = Socket.Bound(fd, loop)
        if (socket.compareAndSet(Socket.Unbound, bound)) return
        bound.close()
        throw TransportException(ClosedFault.ClosedDuring(SocketOperation.Listen))
    }

    override fun isOpen(): Boolean =
        when (val now = socket.value) {
            is Socket.Bound -> now.descriptor.isOpen()
            Socket.Unbound, Socket.Closed -> false
        }

    override suspend fun accept(): Int {
        val bound =
            when (val now = socket.value) {
                is Socket.Bound -> now
                Socket.Unbound, Socket.Closed -> return -EBADF
            }
        while (true) {
            val answer = bound.descriptor.use(-EBADF) { fd -> ditchoom_seat_accept(fd) }
            if (answer != -EAGAIN) return answer
            when (bound.seat.awaitIncoming()) {
                Readiness.Ready -> Unit
                Readiness.Refused, Readiness.Closed -> return bound.seat.closedErrno()
            }
        }
    }

    override fun plain(
        fd: Int,
        config: TcpConfig,
    ): TcpConnection = accepted(fd, config)

    /** The connection owns [fd] once it is made, not before: until then a failure closes it here. */
    private fun accepted(
        fd: Int,
        config: TcpConfig,
    ): EpollAcceptedConnection =
        orClosed(fd) {
            applySocketOptions(fd, config.options)
            EpollAcceptedConnection(fd, config, loops)
        }

    override suspend fun secured(
        fd: Int,
        config: TcpConfig,
        tls: LinuxServerTls,
        arrival: Arrival,
    ): TcpConnection = accepted(fd, config).also { it.acceptTls(tls, arrival) }

    override fun close() {
        when (val was = socket.getAndSet(Socket.Closed)) {
            is Socket.Bound -> was.close()
            Socket.Unbound, Socket.Closed -> Unit
        }
    }
}
