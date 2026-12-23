package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Stack
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.linux.io_uring_prep_accept
import com.ditchoom.io.loop.uring.linux.sockaddr
import com.ditchoom.io.loop.uring.linux.sockaddr_storage
import com.ditchoom.io.loop.uring.linux.socklen_t
import com.ditchoom.io.loop.uring.linux.socklen_tVar
import com.ditchoom.io.loop.uring.unboundedResult
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.tcp.forAccepted
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.acceptEnd
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.EAFNOSUPPORT
import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.ECANCELED
import platform.posix.ECONNABORTED
import platform.posix.EHOSTDOWN
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.EMFILE
import platform.posix.ENETDOWN
import platform.posix.ENFILE
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.ENONET
import platform.posix.EPERM
import platform.posix.EPROTO
import platform.posix.EWOULDBLOCK
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.errno
import platform.posix.if_nametoindex
import platform.posix.listen
import platform.posix.memset
import platform.posix.socket
import kotlin.concurrent.AtomicInt
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration

/**
 * Server socket implementation using io_uring for async accept operations.
 *
 * io_uring provides true async I/O with zero-copy support on Linux 5.1+.
 * Uses IoUringManager for proper completion dispatch and io_uring async cancel
 * for immediate cancellation instead of timeout polling.
 */
@OptIn(ExperimentalForeignApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalSocketApi::class)
class LinuxTcpListener internal constructor(
    private val config: TcpConfig,
    /** Where an accept that leaves the closed listener empty releases it; see [SocketDescriptor]. */
    releaseContext: CoroutineContext,
    /** Makes what a TLS server's connections share, on a thread that may read files. */
    private val openTls: (TlsServerConfig) -> LinuxServerTls = LinuxServerTls::of,
) : PlatformTcpListener,
    TlsTerminatingServer {
    constructor(config: TcpConfig = TcpConfig.Default) : this(config, Dispatchers.Default)

    private val descriptor = SocketDescriptor(releaseContext = releaseContext)
    private var boundPort: Int = -1

    // Atomic flag for thread-safe listening state checks across coroutines
    private val listening = AtomicInt(0) // 0 = not listening, 1 = listening

    /** The wait after an accept the system refused for a shortage. */
    private val acceptPause = AcceptPause(config.clocks)

    override suspend fun bind(
        at: BindTo,
        backlog: Backlog,
    ): Flow<TcpConnection> {
        val effectivePort =
            when (val wanted = at.port) {
                LocalPort.Ephemeral -> 0
                is LocalPort.At -> wanted.port.number
            }
        // The address is bound as typed. A wildcard of either stack is the IPv6 wildcard: its socket takes IPv4 clients as mapped addresses,
        // so `Stack.V6Only` is not exclusive here, as on the JVM (neither has an IPV6_V6ONLY option to set).
        val address =
            when (val wanted = at.address) {
                is BindAddress.AnyAddress ->
                    when (wanted.stack) {
                        Stack.Dual -> null
                        Stack.V4Only -> "0.0.0.0"
                        Stack.V6Only -> "::"
                    }
                is BindAddress.Loopback -> if (wanted.family == IpFamily.V6) "::1" else "127.0.0.1"
                // With its zone: a link-local address is one interface's.
                is BindAddress.At -> wanted.address.toString()
            }
        val queued = backlog.asked()
        bindTo(effectivePort, address, queued)
        // A bind that fails after the descriptor was adopted (the TLS identity cannot be used) is not bound: the listener goes with it,
        // or it would stay open and counted with nothing left that could close it. Cancellation included.
        try {
            return accepting()
        } catch (e: Throwable) {
            withContext(NonCancellable) { close() }
            throw e
        }
    }

    private fun bindTo(
        effectivePort: Int,
        host: String?,
        backlog: Int,
    ) {
        memScoped {
            // Determine address family from host
            val isIPv6Host = host != null && host.contains(':')
            val useIPv6 = isIPv6Host || host == null || host == "::" || host == "0.0.0.0"

            // Create socket (prefer IPv6 for dual-stack support). Close-on-exec: a program we start must not hold the listener open.
            val wantsDualStack = useIPv6 && !isIPv6Host && (host == null || host == "0.0.0.0")
            var fd =
                if (useIPv6) {
                    socket(AF_INET6, SOCK_STREAM or SOCK_CLOEXEC, 0)
                } else {
                    socket(AF_INET, SOCK_STREAM or SOCK_CLOEXEC, 0)
                }
            var inFamily6 = useIPv6
            // A host started without IPv6 (`ipv6.disable=1`, some containers) has no AF_INET6: a listener on every address is then
            // the IPv4 one, as the JDK, Node and Go give it, not a failure.
            if (fd < 0 && errno == EAFNOSUPPORT && wantsDualStack) {
                fd = socket(AF_INET, SOCK_STREAM or SOCK_CLOEXEC, 0)
                inFamily6 = false
            }
            checkSocketResult(fd, "socket")
            descriptor.adopt(fd)

            descriptor.withOpenNow { serverFd -> setUp(serverFd, effectivePort, host, inFamily6, backlog) }
        }
    }

    private suspend fun accepting(): Flow<TcpConnection> {
        val serverTls = config.serverTls
        if (serverTls != null) {
            val tls =
                heldUntilReturned<LinuxServerTls, LinuxServerTls>({ it.release() }) { hold ->
                    withContext(Dispatchers.IO) { openTls(serverTls).also { hold(it) } }
                }
            sharedTls.keep(tls)
            return handshaken(tls)
        }
        // Return a flow that accepts connections using io_uring
        return flow {
            while (coroutineContext.isActive && listening.value == 1) {
                val fd = acceptWithIoUring() ?: continue
                // A failure of this connection alone (its options, a peer already gone) closes it and goes on to the next accept.
                val remotePort = getRemotePort(fd)
                config.preparingAccepted(remotePort, { boundPort }) { adoptPlain(fd) }?.let { handOff(it) }
            }
        }
    }

    private val sharedTls = ListenerTls()

    private fun adoptPlain(fd: Int): TcpConnection {
        // Apply the server's injected config so accepted sockets obey the same read/write policy + buffer factory as clients.
        // The same descriptor mode a client's connect leaves (and the TLS path sets): accept4 hands over a blocking one.
        val wrapper =
            orClosed(fd) {
                setNonBlocking(fd)
                applySocketOptions(fd, config.options)
                LinuxSocketWrapper(config.forAccepted())
            }
        wrapper.adopt(fd)
        return wrapper
    }

    /** Runs [prepare] on an accepted descriptor no socket holds yet: a failure closes it, as nothing else ever would. */
    private inline fun <T> orClosed(
        fd: Int,
        prepare: () -> T,
    ): T {
        var prepared = false
        try {
            return prepare().also { prepared = true }
        } finally {
            if (!prepared) closeSocket(fd)
        }
    }

    /**
     * Accepted connections as they finish their TLS handshakes: each runs its own on its own coroutine, so one slow or hostile
     * client holds up nobody, and a failed one is closed and reported ([HandshakeRefused]) while the listener goes on. At most
     * [MAX_PENDING_HANDSHAKES] are in flight; a connection past that is closed unread.
     */
    private fun handshaken(tls: LinuxServerTls): Flow<TcpConnection> =
        handshakenFlow<AcceptedFd>(
            maxPending = MAX_PENDING_HANDSHAKES,
            timeout = config.connectTimeout,
            clock = config.clocks.monotonic,
            acceptEach = { deliver ->
                while (coroutineContext.isActive && listening.value == 1) {
                    val fd = acceptWithIoUring() ?: continue
                    // The TLS library reads and writes the descriptor itself, and waits on io_uring only when it says so (want read /
                    // want write): a blocking descriptor would park a thread in SSL_accept.
                    // A failure of this connection alone closes it (orClosed) and goes on to the next accept.
                    val accepted =
                        config.preparingAccepted(getRemotePort(fd), { boundPort }) {
                            orClosed(fd) {
                                setNonBlocking(fd)
                                applySocketOptions(fd, config.options)
                                AcceptedFd(fd, getRemotePort(fd))
                            }
                        }
                    if (accepted != null) deliver(accepted)
                }
            },
            closeRaw = { closeSocket(it.fd) },
            handshake = { accepted ->
                // The socket adopts the descriptor first, so a cancellation at any point after closes it with the socket.
                val socket = LinuxTcpConnection(config.forAccepted())
                // No bound of its own: the flow's one bound for the whole handshake (config clock) ends it. A second bound here raced the
                // first at the same instant and gave the refusal either of two reasons.
                socket.acceptTls(accepted.fd, tls, Duration.INFINITE)
                socket
            },
            refused = { accepted, failure -> refused(accepted.remotePort, failure) },
        )

    /** An accepted descriptor and the peer's port, read before anything can close it. */
    private class AcceptedFd(
        val fd: Int,
        val remotePort: Int,
    )

    private fun refused(
        remotePort: Int,
        failure: Throwable,
    ) {
        val typed =
            (failure as? TransportException)?.takeIf { it.failure is TransportFailure.Tls }
                ?: TransportException(TlsFault.HandshakeFailed(PlatformDetail.of(failure.message)), failure)
        config.watch.tell { HandshakeRefused(remotePort, typed, Where.Server(boundPort)) }
    }

    /** Options, bind and listen on the adopted [serverFd]; a failure closes the socket. */
    private fun setUp(
        serverFd: Int,
        effectivePort: Int,
        host: String?,
        useIPv6: Boolean,
        backlog: Int,
    ) {
        val binding = WhileDialing.Binding(if (effectivePort == 0) LocalPort.Ephemeral else LocalPort.At(Port(effectivePort)))
        memScoped {
            try {
                // Set socket options
                setReuseAddr(serverFd)
                setNonBlocking(serverFd)

                // For IPv6 sockets, enable dual-stack (accept both IPv4 and IPv6)
                if (useIPv6 && (host == null || host == "0.0.0.0")) {
                    setIPv6Only(serverFd, false)
                }

                // Prepare address and bind
                val addrLen: socklen_t
                val addrPtr: CPointer<sockaddr>

                if (serverFd != -1 && isSocketIPv6(serverFd)) {
                    val addr = alloc<sockaddr_in6>()
                    memset(addr.ptr, 0, sizeOf<sockaddr_in6>().convert())
                    addr.sin6_family = AF_INET6.convert()
                    addr.sin6_port = htons(effectivePort.toUShort())

                    if (host != null && host != "::" && host != "0.0.0.0") {
                        val result = inet_pton(AF_INET6, host.substringBefore('%'), addr.sin6_addr.ptr)
                        if (result != 1) {
                            throw TransportException(IoFault.InvalidAddress(host))
                        }
                        // The zone is an interface by name or by number: it is the scope of the bind.
                        val zone = host.substringAfter('%', "")
                        if (zone.isNotEmpty()) {
                            val index = zone.toUIntOrNull() ?: if_nametoindex(zone)
                            if (index == 0u) {
                                throw TransportException(TransportFailure.Listen.AddressNotLocal(PlatformDetail.Text("no interface $zone")))
                            }
                            addr.sin6_scope_id = index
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
                            throw TransportException(IoFault.InvalidAddress(host))
                        }
                    } else {
                        addr.sin_addr.s_addr = htonl(INADDR_ANY.convert())
                    }

                    addrLen = sizeOf<sockaddr_in>().convert()
                    addrPtr = addr.ptr.reinterpret()
                }

                // Bind
                val bindResult = socket_bind(serverFd, addrPtr, addrLen)
                checkSocketResult(bindResult, "bind", binding)

                // Get actual bound port (useful when port=0)
                boundPort = getLocalPort(serverFd)

                // Listen
                val listenResult = listen(serverFd, backlog)
                checkSocketResult(listenResult, "listen", binding)

                listening.value = 1
            } catch (e: Exception) {
                // Clean up on bind/listen failure
                listening.value = 0
                descriptor.close()
                throw e
            }
        }
    }

    private suspend fun acceptWithIoUring(): Int? {
        if (listening.value == 0) return null
        return try {
            descriptor.withOpen(::acceptOn)
        } catch (thrown: TransportException) {
            if (thrown.failure !is TransportFailure.Closed) throw thrown
            // Closed before this accept named the descriptor.
            listening.value = 0
            null
        }
    }

    private suspend fun acceptOn(serverFd: Int): Int? {
        // Allocate storage that persists through the async operation
        val clientAddr = nativeHeap.alloc<sockaddr_storage>()
        val clientAddrLen = nativeHeap.alloc<socklen_tVar>()
        clientAddrLen.value = sizeOf<sockaddr_storage>().convert()

        try {
            val addrPtr = clientAddr.ptr.reinterpret<sockaddr>()
            val addrLenPtr = clientAddrLen.ptr

            // A close cancels this accept once the poller has prepared it, and refuses it before then.
            val result =
                descriptor
                    .submit(
                        serverFd,
                        SocketDescriptor.Lane.Read,
                        until = Expiry.Never,
                        // Accepted for a caller cancelled meanwhile, which will never adopt it.
                        abandoned = { accepted -> closeSocket(accepted) },
                    ) { sqe, open ->
                        io_uring_prep_accept(sqe, open, addrPtr, addrLenPtr, SOCK_CLOEXEC)
                    }.unboundedResult()

            return when {
                result >= 0 -> {
                    acceptPause.recovered()
                    result
                }
                else -> {
                    val err = -result
                    when (acceptAnswerOf(err)) {
                        AcceptAnswer.NoneReady -> null
                        // Operation was cancelled via close(), or the socket is closed
                        AcceptAnswer.Closed -> {
                            listening.value = 0
                            null
                        }
                        // The system is short of a descriptor, memory or buffers for this connection: a shortage that passes. The observer is
                        // told, the listener waits (a pause that grows while it lasts) and goes on accepting.
                        AcceptAnswer.Shortage -> {
                            config.watch.tell { droppedAcceptFact(err, boundPort) }
                            acceptPause.shortage()
                            null
                        }
                        // The connection that was queued is gone, or the network under it reported an error (accept(2): pending
                        // network errors on the new socket). Not the listener's failure: it keeps accepting, and says so.
                        AcceptAnswer.Dropped -> {
                            config.watch.tell { droppedAcceptFact(err, boundPort) }
                            null
                        }
                        // An errno no row names: told, named, and the listener waits the same growing pause and goes on. Only a closed
                        // listener ends the flow, so a listener that fails every accept is never silent and never spinning.
                        AcceptAnswer.Unnamed -> {
                            config.watch.tell { droppedAcceptFact(err, boundPort) }
                            acceptPause.shortage()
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

    override fun port(): Port = if (boundPort > 0) Port(boundPort) else throw TcpException(TcpFailure.ListenerNotBound)

    /** Stops listening and cancels a pending accept; the last one out closes the descriptor. */
    override suspend fun close() {
        listening.value = 0
        descriptor.close()
        sharedTls.close()
    }

    private companion object {
        /** Handshakes a server runs at once; a connection past it is closed before it is read. */
        const val MAX_PENDING_HANDSHAKES = 1024
    }
}

/**
 * The accept errnos that mean one queued connection was dropped, not that the listener failed: accept(2) lists them as pending errors
 * on the new socket (ECONNABORTED is the one TCP produces; the others come from the man page's generic list; EPERM is a firewall rule that forbade the connection).
 */
internal val DROPPED_ACCEPTS = setOf(ECONNABORTED, EPROTO, ENETDOWN, EHOSTDOWN, ENONET, EPERM)

/** What the listener does with the errno of an accept that failed. */
internal enum class AcceptAnswer { NoneReady, Closed, Shortage, Dropped, Unnamed }

/** The listener's answer to an accept that failed with [errno]: only a closed listener ends; every other errno is told and waited out. */
internal fun acceptAnswerOf(errno: Int): AcceptAnswer =
    when (errno) {
        EAGAIN, EWOULDBLOCK, EINTR -> AcceptAnswer.NoneReady
        ECANCELED, EBADF, EINVAL -> AcceptAnswer.Closed
        in ACCEPT_SHORTAGES -> AcceptAnswer.Shortage
        in DROPPED_ACCEPTS -> AcceptAnswer.Dropped
        else -> AcceptAnswer.Unnamed
    }

/** The accept errnos for a shortage that passes: no descriptor (process or system), no buffer space, no memory. */
internal val ACCEPT_SHORTAGES = setOf(EMFILE, ENFILE, ENOBUFS, ENOMEM)

/**
 * What the observer is told when an accept dropped a connection with [errno]: the connection from a peer whose port is not known (the
 * accept gave no address), failed as the errno's own leaf, with the code in its text. The listener keeps accepting.
 */
@OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
internal fun droppedAcceptFact(
    errno: Int,
    serverPort: Int,
): AcceptFailed = AcceptFailed(NO_REMOTE_PORT, acceptEnd(mapErrnoToException(errno, "accept")), Where.Server(serverPort))

/** The peer's port of a connection that was dropped before accept could read its address. */
private const val NO_REMOTE_PORT = 0
