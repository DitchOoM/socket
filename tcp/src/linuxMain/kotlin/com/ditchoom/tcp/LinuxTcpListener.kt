package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.linux.io_uring_prep_accept
import com.ditchoom.io.loop.uring.linux.sockaddr
import com.ditchoom.io.loop.uring.linux.sockaddr_storage
import com.ditchoom.io.loop.uring.linux.socklen_tVar
import com.ditchoom.io.loop.uring.unboundedResult
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import platform.posix.EBADF
import platform.posix.SOCK_CLOEXEC
import platform.posix.close
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * Server socket implementation using io_uring for async accept operations: [LinuxAccepting] over accepts that wait on the ring.
 */
internal class LinuxTcpListener(
    config: TcpConfig,
    /** Where an accept that leaves the closed listener empty releases it; see [SocketDescriptor]. */
    releaseContext: CoroutineContext,
    openTls: (TlsServerConfig) -> LinuxServerTls = LinuxServerTls::of,
) : PlatformTcpListener,
    TlsTerminatingServer {
    constructor(config: TcpConfig = TcpConfig.Default) : this(config, Dispatchers.Default)

    private val accepting = LinuxAccepting(config, RingListenerEngine(releaseContext), openTls)

    override suspend fun bind(
        at: BindTo,
        backlog: Backlog,
    ): Flow<TcpConnection> = accepting.bind(at, backlog)

    override fun isListening(): Boolean = accepting.isListening()

    override fun port(): Port = accepting.port()

    override suspend fun close() = accepting.close()
}

@OptIn(ExperimentalForeignApi::class)
private class RingListenerEngine(
    releaseContext: CoroutineContext,
) : ListenerEngine {
    private val descriptor = SocketDescriptor(releaseContext = releaseContext)

    override fun adopt(fd: Int) = descriptor.adopt(fd)

    override fun isOpen(): Boolean = descriptor.isOpen

    override fun close() = descriptor.close()

    override fun plain(
        fd: Int,
        config: TcpConfig,
    ): TcpConnection {
        // The same descriptor mode a client's connect leaves: the ring's accept hands over a blocking one.
        val wrapper =
            orClosed(fd) {
                setNonBlocking(fd)
                applySocketOptions(fd, config.options)
                LinuxSocketWrapper(config)
            }
        wrapper.adopt(fd)
        return wrapper
    }

    // The socket adopts the descriptor first, so a cancellation at any point after closes it with the socket.
    override suspend fun secured(
        fd: Int,
        config: TcpConfig,
        tls: LinuxServerTls,
        arrival: Arrival,
    ): TcpConnection = LinuxTcpConnection(config).also { it.acceptTls(fd, tls, Duration.INFINITE, arrival) }

    override suspend fun accept(): Int =
        try {
            descriptor.withOpen(::acceptOn)
        } catch (thrown: TransportException) {
            if (thrown.failure !is TransportFailure.Closed) throw thrown
            // Closed before this accept named the descriptor.
            -EBADF
        }

    private suspend fun acceptOn(serverFd: Int): Int {
        // Storage that persists through the async operation.
        val clientAddr = nativeHeap.alloc<sockaddr_storage>()
        val clientAddrLen = nativeHeap.alloc<socklen_tVar>()
        clientAddrLen.value = sizeOf<sockaddr_storage>().convert()
        try {
            val addrPtr = clientAddr.ptr.reinterpret<sockaddr>()
            val addrLenPtr = clientAddrLen.ptr
            // A close cancels this accept once the poller has prepared it, and refuses it before then.
            return descriptor
                .submit(
                    serverFd,
                    SocketDescriptor.Lane.Read,
                    until = Expiry.Never,
                    // Accepted for a caller cancelled meanwhile, which will never adopt it.
                    abandoned = { accepted -> closeSocket(accepted) },
                ) { sqe, open ->
                    io_uring_prep_accept(sqe, open, addrPtr, addrLenPtr, SOCK_CLOEXEC)
                }.unboundedResult()
        } finally {
            nativeHeap.free(clientAddr)
            nativeHeap.free(clientAddrLen)
        }
    }
}
