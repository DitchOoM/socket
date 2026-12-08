package com.ditchoom.socket

import com.ditchoom.socket.linux.*
import kotlinx.cinterop.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** A TCP socket of the family [host] is bound on: IPv6, dual-stack, unless [host] is an IPv4 address. */
@OptIn(ExperimentalForeignApi::class)
internal fun listenerSocket(host: String?): Int {
    val family = if (host == null || host == "0.0.0.0" || host.contains(':')) AF_INET6 else AF_INET
    return checkSocketResult(socket(family, SOCK_STREAM, 0), "socket")
}

/** Options, bind and listen on [serverFd]; the port bound, which a [port] of 0 or less leaves to the OS. */
@OptIn(ExperimentalForeignApi::class)
internal fun listenOn(
    serverFd: Int,
    port: Int,
    host: String?,
    backlog: Int,
): Int =
    memScoped {
        val effectivePort = port.coerceAtLeast(0)
        // Set socket options
        setReuseAddr(serverFd)
        setNonBlocking(serverFd)

        // For IPv6 sockets, enable dual-stack (accept both IPv4 and IPv6)
        if (host == null || host == "0.0.0.0") {
            setIPv6Only(serverFd, false)
        }

        // Prepare address and bind
        val addrLen: socklen_t
        val addrPtr: CPointer<sockaddr>

        if (isSocketIPv6(serverFd)) {
            val addr = alloc<sockaddr_in6>()
            memset(addr.ptr, 0, sizeOf<sockaddr_in6>().convert())
            addr.sin6_family = AF_INET6.convert()
            addr.sin6_port = htons(effectivePort.toUShort())

            if (host != null && host != "::" && host != "0.0.0.0") {
                val result = inet_pton(AF_INET6, host, addr.sin6_addr.ptr)
                if (result != 1) {
                    throw SocketIOException("Invalid IPv6 address: $host")
                }
            }
            // sin6_addr is already zeroed (in6addr_any equivalent)

            addrLen = sizeOf<sockaddr_in6>().convert()
            addrPtr = addr.ptr.reinterpret()
        } else {
            val addr = alloc<sockaddr_in>()
            memset(addr.ptr, 0, sizeOf<sockaddr_in>().convert())
            addr.sin_family = AF_INET.convert()
            addr.sin_port = htons(effectivePort.toUShort())

            if (host != null && host != "0.0.0.0") {
                val result = inet_pton(AF_INET, host, addr.sin_addr.ptr)
                if (result != 1) {
                    throw SocketIOException("Invalid IPv4 address: $host")
                }
            } else {
                addr.sin_addr.s_addr = htonl(INADDR_ANY.convert())
            }

            addrLen = sizeOf<sockaddr_in>().convert()
            addrPtr = addr.ptr.reinterpret()
        }

        // Bind
        val bindResult = socket_bind(serverFd, addrPtr, addrLen)
        checkSocketResult(bindResult, "bind")

        // Listen
        val effectiveBacklog = if (backlog <= 0) SOMAXCONN else backlog
        val listenResult = listen(serverFd, effectiveBacklog)
        checkSocketResult(listenResult, "listen")
        getLocalPort(serverFd)
    }

/**
 * Emits [accepted], closing it if its collection is cancelled meanwhile: `emit` refuses a value once the
 * collecting coroutine is cancelled, before any collector holds it, and nobody else ever will. A collection
 * cancelled after the collector received it ends that socket's handling too, so it is closed the same way.
 */
internal suspend fun FlowCollector<ClientSocket>.handOff(accepted: ClientSocket) {
    try {
        emit(accepted)
    } catch (e: CancellationException) {
        if (!currentCoroutineContext().isActive) withContext(NonCancellable) { accepted.close() }
        throw e
    }
}
