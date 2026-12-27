package com.ditchoom.tcp

import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.io.loop.uring.linux.linger
import com.ditchoom.io.loop.uring.linux.sockaddr
import com.ditchoom.io.loop.uring.linux.sockaddr_storage
import com.ditchoom.io.loop.uring.linux.socklen_tVar
import com.ditchoom.outcome.LossKind
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.fault
import kotlinx.cinterop.*
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.EACCES
import platform.posix.EADDRINUSE
import platform.posix.EADDRNOTAVAIL
import platform.posix.EAFNOSUPPORT
import platform.posix.EAGAIN
import platform.posix.EALREADY
import platform.posix.EBADF
import platform.posix.ECANCELED
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.ECONNRESET
import platform.posix.EDESTADDRREQ
import platform.posix.EFAULT
import platform.posix.EHOSTDOWN
import platform.posix.EHOSTUNREACH
import platform.posix.EINPROGRESS
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.EISCONN
import platform.posix.EMFILE
import platform.posix.EMSGSIZE
import platform.posix.ENETDOWN
import platform.posix.ENETUNREACH
import platform.posix.ENFILE
import platform.posix.ENOBUFS
import platform.posix.ENODEV
import platform.posix.ENOMEM
import platform.posix.ENONET
import platform.posix.ENOPROTOOPT
import platform.posix.ENOTCONN
import platform.posix.ENOTSOCK
import platform.posix.EOPNOTSUPP
import platform.posix.EPERM
import platform.posix.EPIPE
import platform.posix.EPROTO
import platform.posix.EPROTONOSUPPORT
import platform.posix.EPROTOTYPE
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
import platform.posix.memcmp
import platform.posix.memset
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
    context: WhileDialing,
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
 * handleWriteError, connectWithIoUring) delegate here. Each row cites its condition in the kernel (linux v6.18) as
 * platform-error-map-2026-12-20 section 11.2 names it (L-rows). A code with no row is [IoFault.Unmapped], the errno kept raw.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun mapErrnoToException(
    errorCode: Int,
    operation: String,
    context: WhileDialing = notDialing(operation),
): TransportException {
    ErrnosSeen.note(errorCode, operation)
    val errorMessage = strerror(errorCode)?.toKString() ?: "Unknown error"
    val message = "$operation failed: $errorMessage (errno=$errorCode)"
    val established = endsAnEstablishedLink(context, operation)
    val opening = isConnectCall(operation)
    val detail = PlatformDetail.Text(message)
    val code = PlatformCode.Errno(errorCode)
    return when {
        // L10 (tcp_timer.c:263-294,431,820-838 @ v6.18) and L8 (tcp_timer.c:75-77, tcp_ipv4.c:646-652,390): the kernel's timer gave up, with ETIMEDOUT
        // or with the ICMP errno it kept as the soft error (platform-error-map-2026-12-20 section 11.1 finding 1: the same event).
        established && errorCode in TIMER_GAVE_UP ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.PeerUnanswered, detail))
        // ENETDOWN (tcp_ipv4.c, ipv6/route.c): this device's own network is down, which no timer had to find out.
        established && errorCode == ENETDOWN ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.NetworkGone, detail))
        // L26 (tcp_diag.c:642-653, tcp.c:5014-5060 @ v6.18; Android netd NetlinkHandler.cpp:124-155): SOCK_DESTROY, as netd does to a removed address's sockets.
        established && errorCode == ECONNABORTED ->
            TransportException(TransportFailure.Closed.LinkLost(LossKind.DestroyedByOs, detail))
        // L26b (af_inet.c:733-736 @ v6.18): a connect that ended in CLOSE with no error pending; a SOCK_DESTROY during the connect lands here with ECONNABORTED set.
        opening && errorCode == ECONNABORTED && context is WhileDialing.To ->
            TransportException(TransportFailure.Connect.LinkLost(context.dialed, LossKind.DestroyedByOs, detail))
        // L9 (tcp_timer.c:249-261,291-294,75-77 @ v6.18): the SYN retransmissions reached tcp_syn_retries with no ICMP soft error recorded.
        opening && errorCode == ETIMEDOUT && context is WhileDialing.To ->
            TransportException(TransportFailure.Connect.OsTimedOut(context.dialed, detail))
        // L22 (inet_hashtables.c:1140-1147,596-603 @ v6.18): no free ephemeral port, or the 4-tuple is held by a socket not in TIME_WAIT.
        opening && errorCode == EADDRNOTAVAIL && context is WhileDialing.To ->
            TransportException(TransportFailure.Connect.NoLocalPort(context.dialed, detail))
        // L30, L31, L32 (icmp.c:131-132,143-144,151-156 + tcp_ipv4.c:613-627 @ v6.18): an ICMP protocol-unreachable, source-route-failed or
        // host-unknown/isolated arrived in SYN_SENT.
        opening && errorCode == ENOPROTOOPT && context is WhileDialing.To ->
            TransportException(TransportFailure.Connect.Refused(context.dialed, detail))
        opening && (errorCode == EOPNOTSUPP || errorCode == EHOSTDOWN || errorCode == ENONET) && context is WhileDialing.To ->
            TransportException(TransportFailure.Connect.HostUnreachable(context.dialed, detail))
        // L18 (fib_semantics.c:121-123, ipv6/route.c:307-313,1086, ipv6/icmp.c:1113-1115,1129-1135, socket.c:1560,2098, tcp_ipv4.c:220 @ v6.18): EACCES is a
        // prohibit route, an ICMPv6 admin-prohibited or a security module, and EPERM a cgroup BPF program or a security module; the errno cannot tell them apart.
        opening && (errorCode == EACCES || errorCode == EPERM) -> accessDenied(context, NetworkAccess.SystemPolicy, code, detail)
        // L23b (fib_semantics.c:113-115,129-135, fib_trie.c:1578-1581, ipv6/route.c:319-325,1084 @ v6.18): a blackhole route; our sockaddr cannot fail the argument checks.
        operation == "connect" && errorCode == EINVAL -> accessDenied(context, NetworkAccess.RoutePolicy, code, detail)
        // L19, L20, L21 (af_inet.c:509-514, inet_connection_sock.c:520, af_inet.c:504-507 @ v6.18): at a bind or listen.
        context is WhileDialing.Binding && errorCode == EACCES ->
            TransportException(TransportFailure.Listen.PermissionDenied(context.port, detail))
        context is WhileDialing.Binding && errorCode == EADDRINUSE ->
            TransportException(TransportFailure.Listen.AddressInUse(context.port, detail))
        // ENODEV (ipv6/af_inet6.c __inet6_bind): the scope id of a link-local address is the number of no interface.
        context is WhileDialing.Binding && (errorCode == EADDRNOTAVAIL || errorCode == ENODEV) ->
            TransportException(TransportFailure.Listen.AddressNotLocal(detail))
        // L24c (af_inet.c:916-918 @ v6.18): inet_shutdown answers ENOTCONN in TCP_CLOSE, where a received RST leaves a connection that was up
        // (tcp_reset -> tcp_done). closeWrite shuts down only a connection this side opened or accepted, so the peer's reset beat the FIN: the
        // JDK's own shutdown swallows this errno, and Network.framework maps it to a broken pipe.
        established && operation == "shutdown" && errorCode == ENOTCONN ->
            TransportException(TransportFailure.Closed.ConnectionReset(detail))
        else -> mapPlainErrno(errorCode, operation, message, context)
    }
}

/** The context of a call that is no connect and no bind, named by the [operation] it is. */
internal fun notDialing(operation: String): WhileDialing = WhileDialing.Not(siteOf(operation))

/** The [SocketOperation] a call of this name is, for the failure of an errno no row names. */
internal fun siteOf(operation: String): SocketOperation =
    when (operation) {
        "connect" -> SocketOperation.Connect
        "accept" -> SocketOperation.Accept
        "recv" -> SocketOperation.Read
        "send", "sendmsg" -> SocketOperation.Write
        "shutdown" -> SocketOperation.Shutdown
        "bind", "listen" -> SocketOperation.Listen
        else -> SocketOperation.Open
    }

/** The errno table for everything the rows in [mapErrnoToException] do not claim. */
private fun mapPlainErrno(
    errorCode: Int,
    operation: String,
    message: String,
    context: WhileDialing,
): TransportException {
    val detail = PlatformDetail.Text(message)
    val code = PlatformCode.Errno(errorCode)
    return when (errorCode) {
        // L2 (tcp.c:2745-2747,1158-1162 @ v6.18): TCP sets ECONNREFUSED only for SYN_SENT, so on any other call an op ran before the connect finished.
        ECONNREFUSED ->
            connectFailure(context, {
                context.rejected(code, detail)
            }) { TransportException(TransportFailure.Connect.Refused(it, detail)) }
        ECONNRESET, ECONNABORTED -> TransportException(TransportFailure.Closed.ConnectionReset(detail))
        // L24, L24b, L24c (tcp.c:2650-2652,2753-2758, stream.c:69-71, af_inet.c:916-918 @ v6.18): never connected, so the call itself was wrong.
        ENOTCONN ->
            TransportException(
                when (context.site) {
                    SocketOperation.Read, SocketOperation.Write, SocketOperation.Shutdown -> context.rejected(code, detail)
                    else -> context.unmapped(code, detail)
                },
            )
        EPIPE, ESHUTDOWN -> TransportException(TransportFailure.Closed.BrokenPipe(detail))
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
        //   deliver. See LinuxCloseCancelTests + LinuxExceptionMappingTests.
        EBADF, ECANCELED -> TransportException(ClosedFault.Platform(detail))
        // The same cancel, for an operation the kernel had moved to one of its workers: the worker is interrupted, and net.c (io_recv, io_send,
        // io_sendmsg) turns its -ERESTARTSYS into -EINTR. Nothing else interrupts a read or a write on the ring. An accept looks again.
        EINTR ->
            TransportException(
                when (context.site) {
                    SocketOperation.Read, SocketOperation.Write -> ClosedFault.Platform(detail)
                    else -> context.unmapped(code, detail)
                },
            )
        ENETUNREACH, ENETDOWN ->
            connectFailure(context, {
                context.unmapped(code, detail)
            }) { TransportException(TransportFailure.Connect.NetworkUnreachable(it, detail)) }
        EHOSTUNREACH ->
            connectFailure(context, {
                context.unmapped(code, detail)
            }) { TransportException(TransportFailure.Connect.HostUnreachable(it, detail)) }
        // L11, L12 (timeout.c:78,272,337,341, io_uring.c:2044-2049, net.c:427-428,793-794 @ v6.18): ETIME comes only from io_uring timeout ops, so on
        // a recv or send it is a call the library made wrongly. EAGAIN does come from a send or a recv, and never reaches this table there: it is
        // StreamAnswer.Again. The row stays for a caller that asks the table itself.
        // At a connect (L13, net.c:1797-1803) no path was found for EAGAIN, so it stays raw.
        ETIME, EAGAIN, EWOULDBLOCK ->
            TransportException(
                when (context.site) {
                    SocketOperation.Read, SocketOperation.Write -> context.rejected(code, detail)
                    else -> context.unmapped(code, detail)
                },
            )
        // L10 outside an established link: ETIMEDOUT at an accept, a bind or an open has no row.
        // The kernel could not allocate memory for the operation — a typed connect failure
        // rather than an opaque I/O error, so callers can branch on TransportFailure.Connect.OutOfMemory.
        // ENOBUFS (L15; socket(2) "insufficient memory") is the same shortage.
        ENOMEM, ENOBUFS ->
            reasonFailure(context, TransportFailure.Resource.OutOfMemory(detail)) {
                TransportException(TransportFailure.Connect.OutOfMemory(it, detail))
            }
        EMFILE, ENFILE -> descriptorsExhausted(errorCode, message, context)
        // L23 (tcp_ipv4.c:239,242,249, af_inet.c:656-669,198-199 @ v6.18): our own call passed a bad pointer, family, state or option.
        EFAULT, ENOTSOCK, EAFNOSUPPORT, EISCONN, EALREADY, EDESTADDRREQ, EPROTOTYPE, EPROTONOSUPPORT, EINPROGRESS ->
            TransportException(context.rejected(code, detail))
        EINVAL -> TransportException(context.rejected(code, detail))
        // L13, L15, L25, L28, L33 and every errno no row names: kept raw, never retried as it is.
        else -> TransportException(context.unmapped(code, detail))
    }
}

/** Whether [operation] under [context] is a read, a write or a shutdown on a link that was up, rather than a connect, a socket, an option, a bind or an accept. */
private fun endsAnEstablishedLink(
    context: WhileDialing,
    operation: String,
): Boolean =
    context is WhileDialing.Not &&
        when (siteOf(operation)) {
            SocketOperation.Read, SocketOperation.Write, SocketOperation.Shutdown -> true
            // An option, a flag, a bind or an accept is no I/O on the link: its failure is not the link's loss.
            else -> false
        }

/** Whether [operation] is the call that opens the connection: a failure of it never reaches [TransportFailure.Closed]. */
private fun isConnectCall(operation: String): Boolean = operation == "connect" || operation == "socket"

/** The errnos the kernel's TCP timer ends an established link with: ETIMEDOUT, or the last soft error it kept instead. */
private val TIMER_GAVE_UP =
    setOf(ETIMEDOUT, ENETUNREACH, EHOSTUNREACH, EHOSTDOWN, ENONET, EPROTO, ENOPROTOOPT, EOPNOTSUPP, EMSGSIZE)

/** A connect or socket call that the system's policy refused: [access] named, over the dialed address when there is one. */
private fun accessDenied(
    context: WhileDialing,
    access: NetworkAccess,
    code: PlatformCode,
    detail: PlatformDetail,
): TransportException =
    connectFailure(context, {
        context.unmapped(code, detail)
    }) { TransportException(TransportFailure.Connect.AccessDenied(it, access, detail)) }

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
internal fun throwSocketException(
    operation: String,
    context: WhileDialing = notDialing(operation),
): Nothing = throw mapErrnoToException(errno, operation, context)

/**
 * Throw exception from a negative result code.
 */
internal fun throwFromResult(
    result: Int,
    operation: String,
    context: WhileDialing = notDialing(operation),
): Nothing = throw mapErrnoToException(-result, operation, context)

/**
 * Check if an operation succeeded, throw exception if not.
 */
@OptIn(ExperimentalForeignApi::class)
internal inline fun checkSocketResult(
    result: Int,
    operation: String,
    context: WhileDialing = notDialing(operation),
): Int {
    if (result < 0) {
        throwSocketException(operation, context)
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
 * Disable Nagle's algorithm: each awaited write goes out at once. Without this a request in two small writes waits for the
 * first one's ACK (44 ms on Linux loopback).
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
 * Apply [TcpOptions] to a socket fd, a dialled one and an accepted one alike, and TCP_NODELAY, which no option turns off.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun applySocketOptions(
    sockfd: Int,
    options: TcpOptions,
) {
    setTcpNoDelay(sockfd)
    for (option in options.enabled) {
        when (option) {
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
 * Whether the connected [sockfd] has the same address at both ends: a client whose ephemeral port equals the port it dialed, on its own
 * machine, connects to itself by TCP simultaneous open (Linux `__inet_hash_connect` allows the port, and nothing listens). Nothing is
 * on the other end, so the connection reads back what it writes. The address bytes are compared as the kernel reports them.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun connectedToItself(sockfd: Int): Boolean =
    memScoped {
        val local = alloc<sockaddr_storage>()
        val remote = alloc<sockaddr_storage>()
        memset(local.ptr, 0, sizeOf<sockaddr_storage>().convert())
        memset(remote.ptr, 0, sizeOf<sockaddr_storage>().convert())
        val localLen = alloc<socklen_tVar>()
        val remoteLen = alloc<socklen_tVar>()
        localLen.value = sizeOf<sockaddr_storage>().convert()
        remoteLen.value = sizeOf<sockaddr_storage>().convert()
        socket_getsockname(sockfd, local.ptr.reinterpret(), localLen.ptr) == 0 &&
            socket_getpeername(sockfd, remote.ptr.reinterpret(), remoteLen.ptr) == 0 &&
            localLen.value == remoteLen.value &&
            memcmp(local.ptr, remote.ptr, localLen.value.convert()) == 0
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
/** The alert of the peer behind the TLS failure on top of this thread's error queue, which stays as it is: ask before [getOpenSSLError]. */
internal fun heardAlert(): HeardAlert {
    val number = ssl_peer_alert()
    return if (number < 0) HeardAlert.NotTold else HeardAlert.numbered(number)
}

/** The TLS failure an open connection's [phase] met, with what is known of the [peer], off the top of this thread's error queue. */
internal fun openFault(
    phase: TlsIoPhase,
    peer: PeerProof,
): TlsFault = heardAlert().fault(phase, peer) { TlsFault.IoFailed(phase, PlatformDetail.Text(getOpenSSLError())) }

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
