package com.ditchoom.tcp

import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.LocalStall
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.io.loop.uring.linux.linger
import com.ditchoom.io.loop.uring.linux.sockaddr
import com.ditchoom.io.loop.uring.linux.sockaddr_storage
import com.ditchoom.io.loop.uring.linux.socklen_tVar
import com.ditchoom.tcp.linux.*
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.*
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.ECANCELED
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.ECONNRESET
import platform.posix.EACCES
import platform.posix.EHOSTDOWN
import platform.posix.EHOSTUNREACH
import platform.posix.EINVAL
import platform.posix.EMSGSIZE
import platform.posix.ENONET
import platform.posix.ENOPROTOOPT
import platform.posix.EOPNOTSUPP
import platform.posix.EPERM
import platform.posix.EPROTO
import platform.posix.EMFILE
import platform.posix.ENETUNREACH
import platform.posix.ENFILE
import platform.posix.ENOMEM
import platform.posix.ENOTCONN
import platform.posix.EPIPE
import platform.posix.ESHUTDOWN
import platform.posix.ETIME
import platform.posix.ETIMEDOUT
import platform.posix.EWOULDBLOCK
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.SO_KEEPALIVE
import platform.posix.SO_LINGER
import platform.posix.SO_RCVBUF
import platform.posix.SO_REUSEADDR
import platform.posix.SO_SNDBUF
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.getsockopt
import platform.posix.setsockopt
import platform.posix.strerror

/**
 * The outcome of a non-blocking connect whose ring completion said [result]: a negative one is that errno,
 * and a 0 can still carry the failure the kernel parked on the socket (a route that vanished between the SYN
 * and its answer: ENETUNREACH, EHOSTUNREACH). Unread, it surfaces as the connection's first send, long after
 * the connect race has crowned this address the winner and cancelled the next one. SO_ERROR is where a
 * non-blocking connect's outcome is defined (connect(2)); reading it clears it.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun throwUnlessConnected(
    fd: Int,
    result: Int,
    context: WhileDialing = WhileDialing.Not,
) {
    if (result < 0) throw mapErrnoToException(-result, "connect", context)
    val parked =
        memScoped {
            val error = alloc<IntVar>()
            val size = alloc<socklen_tVar>()
            size.value = sizeOf<IntVar>().convert()
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, error.ptr, size.ptr) == 0) error.value else 0
        }
    if (parked != 0) throw mapErrnoToException(parked, "connect", context)
}

/**
 * Maps a POSIX errno value to the appropriate [TransportException] subtype.
 *
 * This is the single source of truth for errno → exception mapping on Linux.
 * All call sites (throwSocketException, throwFromResult, handleReadError,
 * handleWriteError, connectWithIoUring) delegate here.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun mapErrnoToException(
    errorCode: Int,
    operation: String,
    context: WhileDialing = WhileDialing.Not,
): TransportException {
    val errorMessage = strerror(errorCode)?.toKString() ?: "Unknown error"
    val message = "$operation failed: $errorMessage (errno=$errorCode)"
    if (endsAnEstablishedLink(context, operation)) {
        linkLostBy(errorCode, message)?.let { return it }
    }
    if (isConnectCall(operation)) {
        accessDeniedBy(errorCode, operation, message, context)?.let { return it }
    }
    return when (errorCode) {
        ECONNREFUSED ->
            connectFailure(
                context,
                PlatformDetail.Text(message),
            ) { TransportException(TransportFailure.Connect.Refused(it, PlatformDetail.of(message))) }
        ECONNRESET, ECONNABORTED -> TransportException(TransportFailure.Closed.ConnectionReset(PlatformDetail.Text(message)))
        ENOTCONN, EPIPE, ESHUTDOWN -> TransportException(TransportFailure.Closed.BrokenPipe(PlatformDetail.Text(message)))
        // The socket's fd is gone underneath an in-flight op — the connection is closed.
        // EBADF: the read path won the peer-close race, ran closeInternal() (fd → -1), and a
        //   concurrent send/recv then hit the closed fd; io_uring finds the number closed when it picks the
        //   request up. ECANCELED: a cancel request ended the op. Closing an fd does NOT cancel a request that
        //   io_uring already holds: the request keeps its own file reference (io_uring.c io_file_get_normal),
        //   so only a cancel (SocketDescriptor.cancelParked, on close) or the ring's teardown ends it. Our
        //   deadline's cancel is not reported here: it is RingCompletion.DeadlineExpired, answered by the caller.
        //   (Coroutine cancellation is handled separately in submitAndWait, which rethrows CancellationException
        //   before reaching here.) Both mean "socket closed", so they must surface as a closed link — not the
        //   generic IoFault — to honour the read/write contract regardless of which errno the kernel happens to
        //   deliver. See LinuxConcurrentCloseTests + LinuxExceptionMappingTests.
        EBADF, ECANCELED -> TransportException(ClosedFault.Platform(PlatformDetail.Text(message)))
        ENETUNREACH ->
            connectFailure(context, PlatformDetail.Text(message)) {
                TransportException(
                    TransportFailure.Connect.NetworkUnreachable(it, PlatformDetail.Text(message)),
                )
            }
        EHOSTUNREACH ->
            connectFailure(context, PlatformDetail.Text(message)) {
                TransportException(
                    TransportFailure.Connect.HostUnreachable(it, PlatformDetail.Text(message)),
                )
            }
        // The kernel's own: TCP gave up (its retransmission, zero-window probe or keepalive timer), or a connect's SYNs went unanswered.
        // Our deadlines never arrive as an errno: they are RingCompletion.DeadlineExpired.
        ETIMEDOUT, ETIME ->
            TransportException(
                TransportFailure.Timeout.Platform(PlatformDetail.Text("$operation timed out"), LocalStall.Unsupported),
            )
        EAGAIN, EWOULDBLOCK ->
            TransportException(
                TransportFailure.Timeout.Platform(PlatformDetail.Text("$operation timed out"), LocalStall.Unsupported),
            )
        // The kernel could not allocate memory for the operation — a typed connect failure
        // rather than an opaque I/O error, so callers can branch on TransportFailure.Connect.OutOfMemory.
        ENOMEM ->
            reasonFailure(context, TransportFailure.Resource.OutOfMemory(PlatformDetail.Text(message))) {
                TransportException(TransportFailure.Connect.OutOfMemory(it, PlatformDetail.Text(message)))
            }
        EMFILE, ENFILE -> descriptorsExhausted(errorCode, message, context)
        else -> TransportException(IoFault.Platform(PlatformDetail.Text(message)))
    }
}

/** Whether [operation] under [context] is a read or write on a link that was up, rather than a connect, a socket, a bind or an accept. */
private fun endsAnEstablishedLink(
    context: WhileDialing,
    operation: String,
): Boolean = context is WhileDialing.Not && !isConnectCall(operation) && operation != "accept"

/** Whether [operation] is the call that opens the connection: a failure of it never reaches [TransportFailure.Closed]. */
private fun isConnectCall(operation: String): Boolean = operation == "connect" || operation == "socket"

/**
 * The kernel's errnos for a link that was up and is gone with nobody's close, or null when [errorCode] is not one of them.
 *
 * The kernels hide the ICMP reason behind ETIMEDOUT, so the soft errors below are the same event as ETIMEDOUT: the retransmission,
 * zero-window-probe or keepalive timer gave up (platform-error-map-2026-12-20 section 11.1 finding 1).
 */
private fun linkLostBy(
    errorCode: Int,
    message: String,
): TransportException? =
    when (errorCode) {
        // L10 (tcp_timer.c:263-294,431,820-838) and L8 (tcp_timer.c:75-77, tcp_ipv4.c:646-652,390 @ v6.18): the timer gave up, with or without an ICMP reason kept as the soft error.
        ETIMEDOUT, ENETUNREACH, EHOSTUNREACH, EHOSTDOWN, ENONET, EPROTO, ENOPROTOOPT, EOPNOTSUPP, EMSGSIZE ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, PlatformDetail.Text(message)))
        // L26 (tcp_diag.c:642-653, tcp.c:5014-5060; Android netd NetlinkHandler.cpp:124-155 @ v6.18): SOCK_DESTROY, as netd does to a removed address's sockets.
        ECONNABORTED -> TransportException(TransportFailure.Closed.LinkLost(LossKind.DestroyedByOs, PlatformDetail.Text(message)))
        else -> null
    }

/** A connect or socket call the system's policy refused, or null when [errorCode] is not one of those. */
private fun accessDeniedBy(
    errorCode: Int,
    operation: String,
    message: String,
    context: WhileDialing,
): TransportException? {
    val access =
        when {
            // L18 (fib_semantics.c:121-123, ipv6/route.c:307-313,1086, ipv6/icmp.c:1113-1115,1129-1135, socket.c:1560,2098, tcp_ipv4.c:220 @ v6.18):
            // EACCES is a prohibit route, an ICMPv6 admin-prohibited or a security module, and EPERM a cgroup BPF program or a security module. The
            // errno cannot tell them apart, so both are named as the system's policy.
            errorCode == EACCES || errorCode == EPERM -> NetworkAccess.SystemPolicy
            // L23b (fib_semantics.c:113-115,129-135, fib_trie.c:1578-1581, ipv6/route.c:319-325,1084 @ v6.18): a blackhole route; the bad-argument checks cannot fire for our sockaddr.
            errorCode == EINVAL && operation == "connect" -> NetworkAccess.RoutePolicy
            else -> return null
        }
    return connectFailure(context, PlatformDetail.Text(message)) {
        TransportException(TransportFailure.Connect.AccessDenied(it, access, PlatformDetail.Text(message)))
    }
}

/** `EMFILE` / `ENFILE` as the exhaustion it is, with the process's limit read now. */
@OptIn(InternalSocketApi::class, ExperimentalForeignApi::class)
private fun descriptorsExhausted(
    errorCode: Int,
    message: String,
    context: WhileDialing,
): TransportException {
    val exhaustion = descriptorExhaustion(if (errorCode == ENFILE) DescriptorTable.System else DescriptorTable.Process)
    val detail = PlatformDetail.Text(message)
    return reasonFailure(context, TransportFailure.Resource.DescriptorsExhausted(exhaustion, detail)) {
        TransportException(TransportFailure.Connect.DescriptorsExhausted(it, exhaustion, detail))
    }
}

/**
 * Maps POSIX errno values to appropriate socket exceptions.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun throwSocketException(operation: String): Nothing = throw mapErrnoToException(errno, operation)

/**
 * Throw exception from a negative result code.
 */
internal fun throwFromResult(
    result: Int,
    operation: String,
    context: WhileDialing = WhileDialing.Not,
): Nothing = throw mapErrnoToException(-result, operation, context)

/**
 * Check if an operation succeeded, throw exception if not.
 */
@OptIn(ExperimentalForeignApi::class)
internal inline fun checkSocketResult(
    result: Int,
    operation: String,
): Int {
    if (result < 0) {
        throwSocketException(operation)
    }
    return result
}

/**
 * Set socket to non-blocking mode.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun setNonBlocking(sockfd: Int) {
    val flags = fcntl(sockfd, F_GETFL, 0)
    checkSocketResult(flags, "fcntl(F_GETFL)")
    checkSocketResult(fcntl(sockfd, F_SETFL, flags or O_NONBLOCK), "fcntl(F_SETFL)")
}

/** Makes the next close of [sockfd] reset the connection (`SO_LINGER` on, zero seconds): what is unsent is dropped. Best effort. */
@OptIn(ExperimentalForeignApi::class)
internal fun setLingerReset(sockfd: Int) {
    memScoped {
        val linger = alloc<linger>()
        linger.l_onoff = 1
        linger.l_linger = 0
        setsockopt(sockfd, SOL_SOCKET, SO_LINGER, linger.ptr, sizeOf<linger>().convert())
    }
}

/**
 * Disable Nagle's algorithm for low-latency sends.
 * Without this, small writes are delayed ~200ms waiting for ACKs (Nagle + delayed ACK interaction).
 */
@OptIn(ExperimentalForeignApi::class)
internal fun setTcpNoDelay(sockfd: Int) {
    memScoped {
        val optval = alloc<IntVar>()
        optval.value = 1
        checkSocketResult(
            setsockopt(sockfd, IPPROTO_TCP, TCP_NODELAY, optval.ptr, sizeOf<IntVar>().convert()),
            "setsockopt(TCP_NODELAY)",
        )
    }
}

/**
 * Enable SO_REUSEADDR on a socket.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun setReuseAddr(sockfd: Int) {
    memScoped {
        val optval = alloc<IntVar>()
        optval.value = 1
        checkSocketResult(
            setsockopt(sockfd, SOL_SOCKET, SO_REUSEADDR, optval.ptr, sizeOf<IntVar>().convert()),
            "setsockopt(SO_REUSEADDR)",
        )
    }
}

/**
 * Apply [TcpOptions] to a socket fd.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun applySocketOptions(
    sockfd: Int,
    options: TcpOptions,
) {
    for (option in options.enabled) {
        when (option) {
            TcpOption.NoDelay -> setTcpNoDelay(sockfd)
            TcpOption.ReuseAddress -> setReuseAddr(sockfd)
            TcpOption.KeepAlive -> setKeepAlive(sockfd)
        }
    }
    (options.receiveBuffer as? KernelBuffer.Bytes)?.let { setSocketReceiveBuffer(sockfd, it.size.toIntClamped()) }
    (options.sendBuffer as? KernelBuffer.Bytes)?.let { setSocketSendBuffer(sockfd, it.size.toIntClamped()) }
}

@OptIn(ExperimentalForeignApi::class)
private fun setKeepAlive(sockfd: Int) {
    memScoped {
        val optval = alloc<IntVar>()
        optval.value = 1
        checkSocketResult(
            setsockopt(sockfd, SOL_SOCKET, SO_KEEPALIVE, optval.ptr, sizeOf<IntVar>().convert()),
            "setsockopt(SO_KEEPALIVE)",
        )
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun setSocketReceiveBuffer(
    sockfd: Int,
    size: Int,
) {
    memScoped {
        val optval = alloc<IntVar>()
        optval.value = size
        checkSocketResult(
            setsockopt(sockfd, SOL_SOCKET, SO_RCVBUF, optval.ptr, sizeOf<IntVar>().convert()),
            "setsockopt(SO_RCVBUF)",
        )
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun setSocketSendBuffer(
    sockfd: Int,
    size: Int,
) {
    memScoped {
        val optval = alloc<IntVar>()
        optval.value = size
        checkSocketResult(
            setsockopt(sockfd, SOL_SOCKET, SO_SNDBUF, optval.ptr, sizeOf<IntVar>().convert()),
            "setsockopt(SO_SNDBUF)",
        )
    }
}

/**
 * Get local port number from socket (supports both IPv4 and IPv6).
 */
@OptIn(ExperimentalForeignApi::class)
internal fun getLocalPort(sockfd: Int): Int {
    memScoped {
        val addr = alloc<sockaddr_storage>()
        val addrLen = alloc<socklen_tVar>()
        addrLen.value = sizeOf<sockaddr_storage>().convert()

        val sockaddrPtr = addr.ptr.reinterpret<sockaddr>()
        if (socket_getsockname(sockfd, sockaddrPtr, addrLen.ptr) == 0) {
            return getPortFromSockaddr(sockaddrPtr, addr.ss_family.toInt())
        }
    }
    return -1
}

/**
 * Get remote port number from socket (supports both IPv4 and IPv6).
 */
@OptIn(ExperimentalForeignApi::class)
internal fun getRemotePort(sockfd: Int): Int {
    memScoped {
        val addr = alloc<sockaddr_storage>()
        val addrLen = alloc<socklen_tVar>()
        addrLen.value = sizeOf<sockaddr_storage>().convert()

        val sockaddrPtr = addr.ptr.reinterpret<sockaddr>()
        if (socket_getpeername(sockfd, sockaddrPtr, addrLen.ptr) == 0) {
            return getPortFromSockaddr(sockaddrPtr, addr.ss_family.toInt())
        }
    }
    return -1
}

/**
 * Extract port from sockaddr based on address family.
 */
@OptIn(ExperimentalForeignApi::class)
private fun getPortFromSockaddr(
    addr: CPointer<sockaddr>,
    family: Int,
): Int =
    when (family) {
        AF_INET -> {
            val addr4 = addr.reinterpret<sockaddr_in>().pointed
            ntohs(addr4.sin_port).toInt()
        }
        AF_INET6 -> {
            val addr6 = addr.reinterpret<sockaddr_in6>().pointed
            ntohs(addr6.sin6_port).toInt()
        }
        else -> -1
    }

/**
 * Check if a socket is IPv6.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun isSocketIPv6(sockfd: Int): Boolean {
    memScoped {
        val addr = alloc<sockaddr_storage>()
        val addrLen = alloc<socklen_tVar>()
        addrLen.value = sizeOf<sockaddr_storage>().convert()

        val sockaddrPtr = addr.ptr.reinterpret<sockaddr>()
        if (socket_getsockname(sockfd, sockaddrPtr, addrLen.ptr) == 0) {
            return addr.ss_family.toInt() == AF_INET6
        }
    }
    return false
}

/**
 * Set IPV6_V6ONLY socket option.
 * When set to false, allows IPv6 socket to accept IPv4 connections (dual-stack).
 */
@OptIn(ExperimentalForeignApi::class)
internal fun setIPv6Only(
    sockfd: Int,
    v6Only: Boolean,
) {
    memScoped {
        val optval = alloc<IntVar>()
        optval.value = if (v6Only) 1 else 0
        setsockopt(sockfd, IPPROTO_IPV6, IPV6_V6ONLY, optval.ptr, sizeOf<IntVar>().convert())
    }
}

/**
 * Close a socket file descriptor.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun closeSocket(sockfd: Int) {
    if (sockfd >= 0) {
        close(sockfd)
    }
}

/**
 * Get OpenSSL error string.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun getOpenSSLError(): String {
    val errorCode = ERR_get_error()
    if (errorCode == 0u) return "Unknown SSL error"

    memScoped {
        val buffer = allocArray<ByteVar>(256)
        ERR_error_string_n(errorCode, buffer, 256u)
        return buffer.toKString()
    }
}
