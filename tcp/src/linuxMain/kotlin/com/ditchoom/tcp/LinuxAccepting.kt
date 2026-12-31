package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Stack
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.io.loop.uring.linux.sockaddr
import com.ditchoom.io.loop.uring.linux.socklen_t
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.tcp.forAccepted
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.HandshakesTurnedAway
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
import kotlin.coroutines.coroutineContext

/** What a listener asks of the engine its socket waits on. */
internal interface ListenerEngine {
    /** The listening socket [fd] is the engine's from now on, closed by [close]; one that comes after a [close] is closed at once, and this throws. */
    fun adopt(fd: Int)

    fun isOpen(): Boolean

    /** The next connection's descriptor, or the negative errno its accept was refused with; `-EBADF` once the listener is closed. */
    suspend fun accept(): Int

    /** The plain connection on the accepted [fd], which it takes over: a failure closes it. */
    fun plain(
        fd: Int,
        config: TcpConfig,
    ): TcpConnection

    /**
     * The connection on the accepted [fd] once its handshake under [tls] is done. It takes [fd] over: whatever this throws is the
     * connection's refusal, and closed it. It has no bound of its own: the caller's cancels it. [arrival] hears whether the client said anything.
     */
    suspend fun secured(
        fd: Int,
        config: TcpConfig,
        tls: LinuxServerTls,
        arrival: Arrival,
    ): TcpConnection

    /** Any thread: ends a pending accept and closes the socket, no earlier than nothing uses it. */
    fun close()
}

/**
 * A listener's binding, its answer to every errno of an accept, and what becomes of an accepted connection: one logic for both engines.
 */
@OptIn(ExperimentalForeignApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalSocketApi::class)
internal class LinuxAccepting(
    private val config: TcpConfig,
    private val engine: ListenerEngine,
    /** Makes what a TLS server's connections share, on a thread that may read files. */
    private val openTls: (TlsServerConfig) -> LinuxServerTls,
) : PlatformTcpListener {
    private var boundPort: Int = -1

    // Atomic flag for thread-safe listening state checks across coroutines
    private val listening = AtomicInt(0) // 0 = not listening, 1 = listening

    /** The wait after an accept the system refused for a shortage. */
    private val acceptPause = AcceptPause(config.clocks)

    /** The accepts since the collector's thread was last given up: one that finds a connection queued does not suspend. */
    private val inARow = InlineRun()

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
            val port =
                orClosed(fd) {
                    setUp(fd, effectivePort, host, inFamily6, backlog)
                    // The actual bound port (useful when port=0).
                    getLocalPort(fd)
                }
            engine.adopt(fd)
            boundPort = port
            listening.value = 1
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
        return flow {
            while (coroutineContext.isActive && listening.value == 1) {
                val fd = acceptNext() ?: continue
                // A failure of this connection alone (its options, a peer already gone) closes it and goes on to the next accept.
                val remotePort = getRemotePort(fd)
                config.preparingAccepted(remotePort, { boundPort }) { engine.plain(fd, config.forAccepted()) }?.let { handOff(it) }
            }
        }
    }

    private val sharedTls = ListenerTls()

    /**
     * Accepted connections as they finish their TLS handshakes: each runs its own on its own coroutine, so one slow or hostile
     * client holds up nobody, and a failed one is closed and reported ([HandshakeRefused]) while the listener goes on. At most
     * [MAX_PENDING_HANDSHAKES] are in flight; past that [HandshakePlaces] says who makes room.
     */
    private fun handshaken(tls: LinuxServerTls): Flow<TcpConnection> =
        handshakenFlow<AcceptedFd>(
            maxPending = MAX_PENDING_HANDSHAKES,
            timeout = config.connectTimeout,
            clock = config.clocks.monotonic,
            acceptEach = { deliver ->
                while (coroutineContext.isActive && listening.value == 1) {
                    val fd = acceptNext() ?: continue
                    // A failure of this connection alone closes it (orClosed) and goes on to the next accept.
                    val accepted =
                        config.preparingAccepted(getRemotePort(fd), { boundPort }) {
                            orClosed(fd) {
                                setNonBlocking(fd)
                                applySocketOptions(fd, config.options)
                                withRemoteAddress(fd, none = { AcceptedFd(fd, -1, ClientKey.Untold) }) { address, family ->
                                    AcceptedFd(fd, getPortFromSockaddr(address, family), clientKeyOf(address, family))
                                }
                            }
                        }
                    if (accepted != null) deliver(accepted)
                }
            },
            closeRaw = { closeSocket(it.fd) },
            // No bound of its own: the flow's one bound for the whole handshake (config clock) ends it. A second bound here raced the first
            // at the same instant and gave the refusal either of two reasons.
            handshake = { accepted -> engine.secured(accepted.fd, config.forAccepted(), tls, accepted) },
            refused = { accepted, failure -> refused(accepted.remotePort, failure) },
            turnedAway = { count -> config.watch.tell { HandshakesTurnedAway(count, Where.Server(boundPort)) } },
        )

    /** An accepted descriptor and the peer's address and port, read before anything can close it. */
    private class AcceptedFd(
        val fd: Int,
        val remotePort: Int,
        from: ClientKey,
    ) : AcceptedClient(from)

    private fun refused(
        remotePort: Int,
        failure: Throwable,
    ) {
        val typed =
            (failure as? TransportException)?.takeIf { it.failure is TransportFailure.Tls }
                ?: TransportException(TlsFault.HandshakeFailed(PlatformDetail.of(failure.message)), failure)
        config.watch.tell { HandshakeRefused(remotePort, typed, Where.Server(boundPort)) }
    }

    /** Options, bind and listen on [serverFd]. */
    private fun setUp(
        serverFd: Int,
        effectivePort: Int,
        host: String?,
        useIPv6: Boolean,
        backlog: Int,
    ) {
        val binding = WhileDialing.Binding(if (effectivePort == 0) LocalPort.Ephemeral else LocalPort.At(Port(effectivePort)))
        memScoped {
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

            // Listen
            val listenResult = listen(serverFd, backlog)
            checkSocketResult(listenResult, "listen", binding)
        }
    }

    /** The next connection's descriptor, or null when there is none to hand over: the listener was closed, or the refusal was told and waited out. */
    private suspend fun acceptNext(): Int? {
        // Before the accept: no connection is held yet that a cancel could lose.
        if (inARow.turnDue()) inARow.giveTurn()
        if (listening.value == 0) return null
        val result = engine.accept()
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
    }

    override fun isListening(): Boolean = listening.value == 1 && engine.isOpen()

    override fun port(): Port = if (boundPort > 0) Port(boundPort) else throw TcpException(TcpFailure.ListenerNotBound)

    /** Stops listening and ends a pending accept; the last one out closes the descriptor. */
    override suspend fun close() {
        listening.value = 0
        engine.close()
        sharedTls.close()
    }
}

/** Runs [prepare] on a descriptor no socket holds yet: a failure closes it, as nothing else ever would. */
internal inline fun <T> orClosed(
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
