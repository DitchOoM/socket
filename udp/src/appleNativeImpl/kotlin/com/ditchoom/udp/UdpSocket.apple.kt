@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.transport.AddressFamily
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LocalAddress
import com.ditchoom.transport.SocketAddress
import com.ditchoom.udp.nw.nw_udp_cancel
import com.ditchoom.udp.nw.nw_udp_copy_local_sockaddr
import com.ditchoom.udp.nw.nw_udp_copy_remote_sockaddr
import com.ditchoom.udp.nw.nw_udp_create
import com.ditchoom.udp.nw.nw_udp_set_state_handler
import com.ditchoom.udp.nw.nw_udp_start
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.IPPROTO_IPV6
import platform.posix.IPPROTO_UDP
import platform.posix.IPV6_V6ONLY
import platform.posix.SOCK_DGRAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.SO_REUSEPORT
import platform.posix.SO_SNDBUF
import platform.posix.bind
import platform.posix.close
import platform.posix.errno
import platform.posix.getsockname
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_storage
import platform.posix.socket

/**
 * The Apple/K-N default: a native deterministic factory (ARC-managed `NSMutableData`). Both the
 * NWConnection receive callback and POSIX `recvfrom` copy into the payload's raw native memory, so
 * `BufferFactory.Default` on native (a non-native GC buffer) is unusable.
 */
internal actual val defaultDatagramBufferFactory: BufferFactory = BufferPool.io

/**
 * Apple/K-N [UdpSocket]. `connect()` opens an `nw_connection_t` (NWConnection UDP mode) — the connected,
 * NWPath-aware client path ([NwUdpDatagramChannel]); `bind()` opens a POSIX datagram socket — the
 * unconnected many-peer server path ([PosixUdpDatagramChannel]). This split mirrors the quiche Apple
 * datapath: a server binds one port and demuxes many peers (connectionless, which NWConnection's
 * point-to-point model doesn't fit), while a client benefits from NW's Wi-Fi↔cellular awareness.
 */
@ExperimentalDatagramApi
actual object UdpSocket {
    init {
        SocketAddress.installResolver(AppleSocketAddressResolver)
    }

    @InternalSocketApi
    actual suspend fun bind(
        localHost: String?,
        localPort: Int,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): AddressedDatagramChannel {
        // A wildcard (null host) bind is DUAL-STACK IPv6: bind `::` with IPV6_V6ONLY=0 so the socket
        // receives BOTH ::1 and IPv4 (as ::ffff:a.b.c.d v4-mapped). Apple's NWConnection UDP *client*
        // resolves a name like "localhost" to ::1 by preference on Darwin, so an IPv4-only server would
        // silently never receive its packets (the handshake idle-times-out) — this is what makes a quiche
        // server reachable from the NW client either way. A specific host keeps its address family.
        if (localHost == null) {
            return bindDualStackWildcard(localPort, receiveBufferSize, bufferFactory) { wildcardPortOwnedForIpv4(it) }
        }
        return bindSocket(localHost, localPort, dualStack = false, receiveBufferSize, bufferFactory)
    }

    /**
     * The dual-stack wildcard bind, with [ipv4Port] choosing the port through the IPv4 table first —
     * see [wildcardPortOwnedForIpv4]. A parameter so a test can hand it a port it knows is taken.
     *
     * The probe proves its port free for IPv4 only. `[::]:P` is still refused when `P` is held in the
     * IPv6 table — a `::1`-bound socket, an `IPV6_V6ONLY` one — or taken between the probe's close and
     * this bind. For an ephemeral request any port both families agree on is correct, so a collision
     * draws again with a fresh probe, a bounded number of times; a port the caller named is refused.
     */
    internal suspend fun bindDualStackWildcard(
        localPort: Int,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        ipv4Port: suspend (requestedPort: Int) -> Int,
    ): AddressedDatagramChannel {
        repeat(if (localPort == 0) MAX_WILDCARD_BIND_ATTEMPTS - 1 else 0) {
            try {
                return bindSocket(WILDCARD_V6, ipv4Port(localPort), dualStack = true, receiveBufferSize, bufferFactory)
            } catch (e: UdpBindException) {
                if (e.error !is UdpBindError.AddressInUse) throw e
            }
        }
        return bindSocket(WILDCARD_V6, ipv4Port(localPort), dualStack = true, receiveBufferSize, bufferFactory)
    }

    private suspend fun bindSocket(
        host: String,
        port: Int,
        dualStack: Boolean,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): AddressedDatagramChannel {
        val local = AppleSocketAddressResolver.resolve(host, port) as AppleSocketAddress
        val fd = openSocket(local)
        // No SO_REUSEADDR here: it is multicast-only (see [setReuseAddr]).
        widenSendBuffer(fd)
        if (dualStack) setV6Only(fd, false)
        bindTo(fd, local)
        // Fail fast BEFORE constructing the addressed channel: an AddressedDatagramChannel's
        // localAddress is non-null by construction (getsockname failure is a construct-time error).
        return PosixUdpDatagramChannel(fd, boundAddressOf(fd, local), receiveBufferSize, bufferFactory)
    }

    @InternalSocketApi
    actual suspend fun connect(
        remoteHost: String,
        remotePort: Int,
        localHost: String?,
        localPort: Int,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): ConnectedDatagramChannel =
        // NWConnection assigns the local endpoint itself; localHost/localPort are advisory here (matching
        // the quiche NW client path, which does not bind a specific local address).
        connectNw(remoteHost, remotePort, receiveBufferSize, bufferFactory) { nw_udp_create(remoteHost, remotePort.toString()) }

    /**
     * Await NW readiness on the connection [create] makes and wrap it — every Apple connect, confined to
     * an interface or not. [trace] records each step; a failed connect carries it as a suppressed
     * [NwConnectTimeline].
     */
    internal suspend fun connectNw(
        remoteHost: String,
        remotePort: Int,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        trace: NwConnectTrace = NwConnectTrace(),
        /** The peer's address once the connection is ready; a seam so a test can make this step throw. */
        peerOf: suspend (platform.Network.nw_connection_t) -> SocketAddress = { ready ->
            copyConnectionSockaddr(ready, local = false) ?: resolve(remoteHost, remotePort)
        },
        create: () -> platform.Network.nw_connection_t,
    ): ConnectedDatagramChannel {
        trace.mark("create begun")
        val conn =
            create()
                // NW would not create the connection at all: no error object exists yet, so the
                // reason is the one thing this can be — the platform declined to make a socket.
                ?: throw UdpConnectException(UdpConnectError.SocketUnavailable(ERRNO_NOT_SURFACED))
        trace.mark("created")
        try {
            // Await NW readiness cancellably: a caller's withTimeout (e.g. the QUIC connect timeout) then
            // actually interrupts a stuck connect, and invokeOnCancellation cancels the NWConnection so a
            // timed-out/cancelled connect never leaks the nw_connection_t (B4c/B4d). Terminal NW states
            // surface as a typed [UdpConnectException] instead of a bare error (B4e).
            suspendCancellableCoroutine<Unit> { continuation ->
                val settle = NwConnectSettle(continuation)
                nw_udp_set_state_handler(conn) { state, errorDomain, errorCode, _, pathStatus, unsatisfiedReason, nwEntryNs ->
                    trace.state(state, errorDomain, errorCode, pathStatus, unsatisfiedReason, nwEntryNs.toLong())
                    settle.on(nwConnectVerdict(state, errorDomain, errorCode, pathStatus, unsatisfiedReason))
                }
                nw_udp_start(conn)
                trace.mark("started")
                continuation.invokeOnCancellation {
                    trace.mark("cancelled by the caller")
                    nw_udp_cancel(conn)
                }
            }
        } catch (e: UdpConnectException) {
            nw_udp_cancel(conn)
            e.addSuppressed(NwConnectTimeline(trace.render()))
            throw e
        } catch (t: Throwable) {
            nw_udp_cancel(conn)
            throw t
        }
        // The connection is ready, so it is started, and a started nw_connection_t must be cancelled
        // (connection.h): anything below that throws (the peer lookup resolves a name) takes it down.
        try {
            val peer = peerOf(conn)
            val local = copyConnectionSockaddr(conn, local = true)
            return NwUdpDatagramChannel(
                conn,
                peer,
                local?.let { LocalAddress.of(it) } ?: LocalAddress.Unknown,
                receiveBufferSize,
                bufferFactory,
            )
        } catch (t: Throwable) {
            nw_udp_cancel(conn)
            throw t
        }
    }

    @InternalSocketApi
    actual suspend fun bindMulticast(
        port: Int,
        family: AddressFamily,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): MulticastDatagramChannel {
        val v6 = family == AddressFamily.IPv6
        val wildcard = if (v6) WILDCARD_V6 else WILDCARD_V4
        val local = AppleSocketAddressResolver.resolve(wildcard, port) as AppleSocketAddress
        val fd = openSocket(local)
        // SO_REUSEADDR + SO_REUSEPORT: the normal arrangement so several multicast listeners can share the
        // group's well-known port on one host. A v6 multicast socket is kept v6-only for a clean join family.
        setReuseAddr(fd)
        setReusePort(fd)
        widenSendBuffer(fd)
        if (v6) setV6Only(fd, true)
        bindTo(fd, local)
        // Same fail-fast as bind(): the addressed base channel requires a non-null localAddress.
        val boundLocal = boundAddressOf(fd, local)
        // The multicast channel is handed the base channel, not the descriptor: `fd` now has exactly one
        // owner, and the control plane borrows it back through the same admission the data plane passes.
        val base = PosixUdpDatagramChannel(fd, boundLocal, receiveBufferSize, bufferFactory)
        return MulticastPosixUdpDatagramChannel(ipv6 = v6, base = base)
    }

    actual suspend fun resolve(
        host: String,
        port: Int,
    ): SocketAddress = SocketAddress.resolve(host, port)

    /**
     * `SO_REUSEADDR` is for [bindMulticast] **only** — never a unicast [bind] or [connect].
     *
     * Darwin refuses a duplicate bind of the *identical* address:port even with the option set, which is
     * why the Linux port-theft flake never reproduced here. But an *overlapping* pair is a different
     * check, and it is the pair this module actually produces: [bind] with a null host binds the
     * dual-stack wildcard `::`, and [bind] with a host binds a specific address. Measured on Darwin
     * (macOS 26, arm64) with plain sockets as the control, where the wildcard socket binds first:
     *
     *  - a later specific bind to the same port is refused (`EADDRINUSE`) when plain, and **allowed**
     *    when it carries `SO_REUSEADDR` — the *new* socket's option alone decides it, whatever the
     *    incumbent set;
     *  - once allowed, the more-specific socket then **takes the delivery**: a datagram sent to
     *    `127.0.0.1:port` (v4) or `[::1]:port` (v6) reaches the later binder and the wildcard-bound
     *    server receives nothing.
     *
     * So a server on port `p` goes permanently silent the moment anything in the process binds `p` on a
     * specific address — and with the option on every unicast bind, everything did. That is the same
     * wedge the Linux fix removed, reachable here through the wildcard/specific overlap rather than an
     * exact duplicate. (The other Linux hazard, `bind(port = 0)` re-handing out a live ephemeral port,
     * does *not* reproduce on Darwin: 2000 binds, 2000 distinct ports, with the option set.)
     *
     * UDP has no `TIME_WAIT`, so a unicast bind gains nothing in exchange. Guarded by
     * `AppleUdpBindConformanceTests`.
     */
    private fun setReuseAddr(fd: Int) {
        memScoped {
            val v = alloc<IntVar>()
            v.value = 1
            setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, v.ptr, sizeOf<IntVar>().convert())
        }
    }

    /**
     * Raise `SO_SNDBUF` to the UDP payload ceiling so the socket can actually transmit a datagram of
     * the [DatagramSink.maxWritableSize] this module advertises.
     *
     * Darwin's default `net.inet.udp.maxdgram` is 9216, so without this a send larger than ~9 KB fails
     * `EMSGSIZE` even though the API promises 65507 — measured on macosArm64 as a *silent* drop before
     * the send result was checked. The JDK does the same widening internally, which is why the JVM
     * backend delivers 65507 on the same host; this is what puts the native backends at parity.
     *
     * Best-effort: a kernel that refuses the size leaves the smaller buffer in place, and an oversized
     * send then reports [DatagramSendError.TooLarge] rather than vanishing.
     */
    private fun widenSendBuffer(fd: Int) {
        memScoped {
            val v = alloc<IntVar>()
            v.value = MAX_UDP_DATAGRAM_SIZE.toIntOrThrow()
            setsockopt(fd, SOL_SOCKET, SO_SNDBUF, v.ptr, sizeOf<IntVar>().convert())
        }
    }

    private fun setReusePort(fd: Int) {
        memScoped {
            val v = alloc<IntVar>()
            v.value = 1
            setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, v.ptr, sizeOf<IntVar>().convert())
        }
    }

    /** Toggle `IPV6_V6ONLY` (dual-stack when false). Best-effort — Darwin's default is already 0. */
    private fun setV6Only(
        fd: Int,
        enabled: Boolean,
    ) {
        memScoped {
            val v = alloc<IntVar>()
            v.value = if (enabled) 1 else 0
            setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, v.ptr, sizeOf<IntVar>().convert())
        }
    }

    /**
     * The port a wildcard bind should use, taken from the **IPv4** table first.
     *
     * The wildcard bind above is `::` with `IPV6_V6ONLY = 0` on purpose (see its comment): one socket
     * serving both families, so an `NWConnection` client that resolves `localhost` to `::1` and a peer
     * that dials `127.0.0.1` both reach it. What that socket does not do on Darwin is *own* the IPv4
     * half of its port. A plain `AF_INET` socket may already hold `0.0.0.0:port`; the dual-stack bind
     * still succeeds, and every datagram addressed to `127.0.0.1:port` is delivered to the more
     * specific IPv4 socket. The delivery rule has three shapes: an `AF_INET` **wildcard** holder wins
     * IPv4 and leaves IPv6 alone, while a `127.0.0.1`-specific holder and an `IPV6_V6ONLY` holder both
     * make the dual-stack bind fail outright. So exactly one shape is dangerous, and it is the one that
     * binds first and says nothing.
     *
     * With an ephemeral port that is invisible: `bind(0)` picks from the IPv6 table, so it can hand out
     * a port whose IPv4 half belongs to an unrelated daemon (`homed`, `adb`, …). A QUIC server bound
     * that way never receives an IPv4 client's Initial — the client retransmits for the whole idle
     * timeout and closes with `local: IdleTimeout` over an empty server trace.
     *
     * So an `AF_INET` probe takes the port first — `bind(0)` on it is handed a port free for IPv4 by
     * definition — and is closed before the real socket binds it. UDP has no `TIME_WAIT`, so the port
     * is immediately rebindable. An explicitly requested port whose IPv4 half is taken fails here,
     * rather than succeeding into a socket that is open, healthy and permanently deaf over IPv4.
     *
     * The probe must come first: an `AF_INET` bind *after* a dual-stack bind on the same port is
     * refused, so probing afterwards would only report a conflict with ourselves.
     */
    internal suspend fun wildcardPortOwnedForIpv4(requestedPort: Int): Int {
        val probeLocal = AppleSocketAddressResolver.resolve(WILDCARD_V4, requestedPort) as AppleSocketAddress
        val probeFd = openSocket(probeLocal)
        bindTo(probeFd, probeLocal) // closes probeFd and fails typed if the IPv4 half is taken
        val bound = boundAddressOf(probeFd, probeLocal)
        close(probeFd)
        return bound.port
    }

    /** A datagram socket of [local]'s family, or a typed refusal carrying `socket(2)`'s errno. */
    private fun openSocket(local: AppleSocketAddress): Int {
        val fd = socket(if (local.family == AddressFamily.IPv6) AF_INET6 else AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        if (fd < 0) throw UdpBindException(local.host, local.port, bindErrnoToError())
        return fd
    }

    /** Binds [fd] to [local]; a refusal closes [fd] and throws, typed, with the errno `bind(2)` set. */
    private fun bindTo(
        fd: Int,
        local: AppleSocketAddress,
    ) {
        memScoped {
            val addr = alloc<sockaddr_storage>()
            val len = local.writeSockaddr(addr)
            if (bind(fd, addr.ptr.reinterpret(), len) != 0) {
                val error = bindErrnoToError() // before close(), which may overwrite errno
                close(fd)
                throw UdpBindException(local.host, local.port, error)
            }
        }
    }

    /** The address [fd] is bound to; a `getsockname` failure closes [fd] and throws, typed. */
    private fun boundAddressOf(
        fd: Int,
        local: AppleSocketAddress,
    ): SocketAddress =
        localAddressOf(fd) ?: run {
            val error = UdpBindError.SocketUnavailable(errno)
            close(fd)
            throw UdpBindException(local.host, local.port, error)
        }

    private fun localAddressOf(fd: Int): SocketAddress? =
        memScoped {
            val addr = alloc<sockaddr_storage>()
            val len = alloc<UIntVar>() // socklen_t is uint32 on Darwin
            len.value = sizeOf<sockaddr_storage>().convert()
            if (getsockname(fd, addr.ptr.reinterpret(), len.ptr) != 0) return@memScoped null
            sockaddrToAppleSocketAddress(addr.ptr.reinterpret<sockaddr>())
        }

    private fun copyConnectionSockaddr(
        conn: platform.Network.nw_connection_t,
        local: Boolean,
    ): AppleSocketAddress? =
        memScoped {
            val storage = alloc<sockaddr_storage>()
            val cap = sizeOf<sockaddr_storage>().toInt()
            val len =
                if (local) {
                    nw_udp_copy_local_sockaddr(conn, storage.ptr, cap)
                } else {
                    nw_udp_copy_remote_sockaddr(conn, storage.ptr, cap)
                }
            if (len <= 0) return@memScoped null
            sockaddrToAppleSocketAddress(storage.ptr.reinterpret<sockaddr>())
        }

    private const val WILDCARD_V4 = "0.0.0.0"
    private const val WILDCARD_V6 = "::"

    /** Bounded redraw for an ephemeral wildcard bind — see [bindDualStackWildcard]. */
    private const val MAX_WILDCARD_BIND_ATTEMPTS = 8
}

/** Apple: a connected socket is a Network.framework connection and an any-peer socket a POSIX socket, both behind [DarwinDatagramEngine], over the config's factory. */
@OptIn(InternalDatagramLoopApi::class)
internal actual fun platformLinkEngine(factory: com.ditchoom.buffer.BufferFactory): DatagramEngine? = DarwinDatagramEngine(factory)
