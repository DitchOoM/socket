package com.ditchoom.socket

import com.ditchoom.socket.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlin.concurrent.AtomicInt
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Server socket implementation using io_uring for async accept operations.
 *
 * io_uring provides true async I/O with zero-copy support on Linux 5.1+.
 * Uses IoUringManager for proper completion dispatch and io_uring async cancel
 * for immediate cancellation instead of timeout polling.
 */
@OptIn(ExperimentalForeignApi::class)
class LinuxServerSocket internal constructor(
    private val config: TransportConfig,
    /** Where an accept that leaves the closed listener empty releases it; see [SocketDescriptor]. */
    releaseContext: CoroutineContext,
) : ServerSocket {
    constructor(config: TransportConfig = TransportConfig()) : this(config, Dispatchers.Default)

    private val descriptor = SocketDescriptor(releaseContext = releaseContext)
    private var boundPort: Int = -1

    // Atomic flag for thread-safe listening state checks across coroutines
    private val listening = AtomicInt(0) // 0 = not listening, 1 = listening

    override suspend fun bind(
        port: Int,
        host: String?,
        backlog: Int,
    ): Flow<ClientSocket> {
        descriptor.adopt(listenerSocket(host))
        try {
            boundPort = descriptor.withOpenNow { fd -> listenOn(fd, port, host, backlog) }
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
        listening.value = 1

        // Return a flow that accepts connections using io_uring
        return flow {
            while (coroutineContext.isActive && listening.value == 1) {
                val clientSocket = acceptWithIoUring()
                if (clientSocket != null) {
                    handOff(clientSocket)
                }
            }
        }
    }

    private suspend fun acceptWithIoUring(): ClientSocket? {
        if (listening.value == 0) return null
        return try {
            descriptor.withOpen(::acceptOn)
        } catch (_: SocketClosedException) {
            // Closed before this accept named the descriptor.
            listening.value = 0
            null
        }
    }

    private suspend fun acceptOn(serverFd: Int): ClientSocket? {
        // Allocate storage that persists through the async operation
        val clientAddr = nativeHeap.alloc<sockaddr_storage>()
        val clientAddrLen = nativeHeap.alloc<socklen_tVar>()
        clientAddrLen.value = sizeOf<sockaddr_storage>().convert()

        try {
            val addrPtr = clientAddr.ptr.reinterpret<sockaddr>()
            val addrLenPtr = clientAddrLen.ptr

            // A close cancels this accept once the poller has prepared it, and refuses it before then.
            val result =
                descriptor.submit(
                    serverFd,
                    SocketDescriptor.Lane.Read,
                    timeout = null,
                    // Accepted for a caller cancelled meanwhile, which will never adopt it.
                    abandoned = { accepted -> closeSocket(accepted) },
                ) { sqe, open ->
                    io_uring_prep_accept(sqe, open, addrPtr, addrLenPtr, 0)
                }

            return when {
                result >= 0 -> {
                    // Successfully accepted a connection — apply the server's injected config so
                    // accepted sockets obey the same read/write policy + buffer factory as clients.
                    val wrapper = LinuxSocketWrapper()
                    wrapper.configure(config)
                    wrapper.adopt(result)
                    wrapper
                }
                else -> {
                    val err = -result
                    when (err) {
                        EAGAIN, EWOULDBLOCK, EINTR -> {
                            // No connection ready, return null
                            null
                        }
                        ECANCELED -> {
                            // Operation was cancelled via close()
                            listening.value = 0
                            null
                        }
                        EBADF, EINVAL -> {
                            // Socket closed
                            listening.value = 0
                            null
                        }
                        // No descriptor for the connection: named, not "none ready", which asked again at once.
                        EMFILE, ENFILE -> throw mapErrnoToException(err, "accept")
                        else -> {
                            // Other error - could throw or return null
                            null
                        }
                    }
                }
            }
        } finally {
            nativeHeap.free(clientAddr)
            nativeHeap.free(clientAddrLen)
        }
    }

    override fun isListening(): Boolean = listening.value == 1 && descriptor.isOpen

    override fun port(): Int = boundPort

    /** Stops listening and cancels a pending accept; the last one out closes the descriptor. */
    override suspend fun close() {
        listening.value = 0
        descriptor.close()
        boundPort = -1
    }
}
