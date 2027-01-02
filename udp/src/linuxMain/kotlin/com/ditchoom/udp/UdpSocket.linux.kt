@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, InternalDatagramLoopApi::class, InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.udp

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Stack
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.loop.EpollFailure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PutOn
import com.ditchoom.transport.UdpNotOpened
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.notPut
import com.ditchoom.udp.linux.ditchoom_udp_put_on_interface
import com.ditchoom.udp.linux.socket_bind
import com.ditchoom.udp.linux.socket_connect
import com.ditchoom.udp.linux.socket_getsockname
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.ENODEV
import platform.posix.EPERM
import platform.posix.IPPROTO_IPV6
import platform.posix.IPPROTO_UDP
import platform.posix.IPV6_V6ONLY
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_DGRAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.SO_REUSEPORT
import platform.posix.close
import platform.posix.errno
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_storage
import platform.posix.socket
import platform.posix.socklen_tVar

/**
 * The Linux/K-N default: a native deterministic factory (`malloc`/`free` `NativeBuffer`).
 * `recvmsg` writes into the payload's raw native memory, so — unlike the JVM — `BufferFactory.Default`
 * (a GC `ByteArrayBuffer` with no native address) is *not* usable here.
 */
internal actual val defaultDatagramBufferFactory: BufferFactory = BufferPool.io

/**
 * The clocks a datagram channel's pause after a failed read is measured on. [UdpSocket] takes no configuration yet, so this is its
 * default: the process's, as [defaultDatagramBufferFactory] is its default buffers.
 */
private val datagramClocks: Clocks = Clocks.System

/**
 * Linux/K-N [UdpSocket] on the shared loops, over epoll (see [LinuxDatagramChannelCore]). Sockets match the family of
 * the bind/connect address (an IPv4 literal → `AF_INET`, matching the JVM actual's family-follows-address
 * behavior), so the conformance suite's `127.0.0.1` binds report an IPv4 local address. The addressing
 * mode is fixed here: [bind]/[bindMulticast] construct the addressed channel (non-null `localAddress`,
 * failing fast on getsockname) and [connect] the connected one (typed maybe-known [LocalAddress]).
 */
@ExperimentalDatagramApi
actual object UdpSocket {
    @InternalSocketApi
    actual suspend fun bind(
        at: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        binding: NetworkBinding,
    ): AnyPeerDatagramChannel {
        val local = at.toEndpoint()
        return closedIfSetupFails(openDatagramSocket(local)) { fd ->
            putOn(fd, binding, at.asDialed())
            if (at.isIpv6Alone()) setV6Only(fd)
            // NO SO_REUSEADDR here — see [reuseAddrIsMulticastOnly]. Unicast binds must keep the kernel's
            // duplicate-bind check, or two sockets can share a port and the later binder steals the traffic.
            bindTo(fd, local)
            addressed(fd, local, receiveBufferSize, bufferFactory)
        }
    }

    /**
     * The addressed channel over [fd], bound to [local]. Its localAddress is non-null by construction, so an unreportable
     * getsockname fails fast here, before the channel exists.
     */
    private fun addressed(
        fd: Int,
        local: LinuxEndpoint,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): AnyPeerLinuxDatagramChannel {
        val bound = localAddressOf(fd) ?: throw UdpBindException(local.asBindTo(), UdpBindError.SocketUnavailable(errno))
        return orNoLoop({ none -> UdpBindException(local.asBindTo(), bindErrnoToError(none)) }) {
            AnyPeerLinuxDatagramChannel(
                fd = fd,
                localAddress = bound,
                ipv6 = local.family == IpFamily.V6,
                clocks = datagramClocks,
                receiveBufferSize = receiveBufferSize,
                bufferFactory = bufferFactory,
            )
        }
    }

    /**
     * Runs [setup] on [fd], a fresh descriptor that nothing owns until the channel it returns does: whatever is thrown before that (a
     * refused bind, a constructor that asks the caller's factory) closes it. No step in between closes it itself.
     */
    private inline fun <T> closedIfSetupFails(
        fd: Int,
        setup: (fd: Int) -> T,
    ): T =
        try {
            setup(fd)
        } catch (thrown: Throwable) {
            close(fd)
            throw thrown
        }

    /** [make], which takes a loop: one the kernel cannot give (no descriptor left, no memory) is told as [refused] tells that errno. */
    private inline fun <T> orNoLoop(
        refused: (errno: Int) -> Throwable,
        make: () -> T,
    ): T =
        try {
            make()
        } catch (none: EpollFailure) {
            throw refused(none.errno)
        }

    /** [fd] on the network of [binding] before it binds or connects for [dialed], or a throw: it is never left on another. */
    private fun putOn(
        fd: Int,
        binding: NetworkBinding,
        dialed: Dialed,
    ) {
        val pin =
            when (binding) {
                NetworkBinding.DefaultRoute -> return
                is NetworkBinding.To -> binding.pin
            }
        val put =
            when (pin) {
                is NetworkPin.Interface ->
                    when (ditchoom_udp_put_on_interface(fd, pin.index)) {
                        0 -> PutOn.TheNetwork
                        -EPERM -> PutOn.Refused(NetworkRefusal.NotPermitted)
                        -ENODEV -> PutOn.Refused(NetworkRefusal.NoneIsHere)
                        else -> PutOn.Refused(NetworkRefusal.CannotChoose)
                    }
                is NetworkPin.Handle, is NetworkPin.Kind -> PutOn.Refused(NetworkRefusal.CannotChoose)
            }
        if (put is PutOn.Refused) throw notPut(dialed, put.why)
    }

    @InternalSocketApi
    actual suspend fun connect(
        to: Dial.HostPort,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        binding: NetworkBinding,
    ): OnePeerDatagramChannel {
        val peer = LinuxSocketAddressResolver.resolve(to.host, to.port) as LinuxSocketAddress
        // Every refusal on the way to a connected socket is reported typed, with the errno read at the
        // failing call, so a sealed reason is constructible on Linux.
        val fd = socket(if (peer.family == IpFamily.V6) AF_INET6 else AF_INET, SOCK_DGRAM or SOCK_CLOEXEC, IPPROTO_UDP)
        if (fd < 0) throw UdpConnectException(connectErrnoToError())
        return closedIfSetupFails(fd) {
            putOn(it, binding, Dialed.Target(to))
            connected(it, peer, from, receiveBufferSize, bufferFactory)
        }
    }

    private fun connected(
        fd: Int,
        peer: LinuxSocketAddress,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): OnePeerDatagramChannel {
        // NO SO_REUSEADDR here — see [reuseAddrIsMulticastOnly].
        // Bind the local endpoint only when one was named (else the kernel auto-binds on connect).
        if (from != BindTo.Ephemeral) {
            val local = from.toEndpoint(unspecified = if (peer.family == IpFamily.V6) WILDCARD_V6 else WILDCARD_V4)
            memScoped {
                val addr = alloc<sockaddr_storage>()
                val len = local.writeSockaddr(addr)
                if (socket_bind(fd, addr.ptr.reinterpret(), len) != 0) throw UdpConnectException(connectErrnoToError())
            }
        }
        memScoped {
            val addr = alloc<sockaddr_storage>()
            val len = peer.writeSockaddr(addr)
            if (socket_connect(fd, addr.ptr.reinterpret(), len) != 0) throw UdpConnectException(connectErrnoToError())
        }
        // Connected contract: localAddress is the typed maybe-known state — a failing getsockname
        // degrades to LocalAddress.Unknown rather than aborting a perfectly usable connected socket.
        val local = localAddressOf(fd)?.let { LocalAddress.of(it) } ?: LocalAddress.Unknown
        return orNoLoop({ none -> UdpConnectException(connectErrnoToError(none)) }) {
            OnePeerLinuxDatagramChannel(
                fd = fd,
                peer = peer,
                localAddress = local,
                ipv6 = peer.family == IpFamily.V6,
                clocks = datagramClocks,
                receiveBufferSize = receiveBufferSize,
                bufferFactory = bufferFactory,
            )
        }
    }

    @InternalSocketApi
    actual suspend fun bindMulticast(
        port: LocalPort,
        family: IpFamily,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): MulticastDatagramChannel {
        val v6 = family == IpFamily.V6
        val local = LinuxEndpoint(if (v6) WILDCARD_V6 else WILDCARD_V4, port.number())
        val base =
            closedIfSetupFails(openDatagramSocket(local)) { fd ->
                if (v6) setV6Only(fd)
                // SO_REUSEADDR + SO_REUSEPORT: several multicast listeners can share the group's well-known port.
                bindShared(
                    port = local.portNumber,
                    picked = PickedPort.SharedOnceBound,
                    share = {
                        setReuseAddr(fd)
                        setReusePort(fd)
                    },
                    bind = { bindTo(fd, local) },
                )
                addressed(fd, local, receiveBufferSize, bufferFactory)
            }
        return MulticastLinuxDatagramChannel(ipv6 = v6, base = base)
    }

    private fun LocalPort.number(): Int =
        when (this) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> port.number
        }

    actual suspend fun resolve(
        host: Host,
        port: Port,
    ): Outcome<SocketAddress, UdpNotOpened> = lookedUp(host, port) { LinuxSocketAddressResolver.resolve(host, port) }

    /** A datagram socket of [local]'s family, or a typed refusal carrying `socket(2)`'s errno (no descriptor left, no such family here). */
    private fun openDatagramSocket(local: LinuxEndpoint): Int {
        val fd = socket(if (local.family == IpFamily.V6) AF_INET6 else AF_INET, SOCK_DGRAM or SOCK_CLOEXEC, IPPROTO_UDP)
        if (fd < 0) throw UdpBindException(local.asBindTo(), bindErrnoToError())
        return fd
    }

    private fun BindTo.isIpv6Alone(): Boolean =
        when (val wanted = address) {
            is BindAddress.AnyAddress -> wanted.stack == Stack.V6Only
            is BindAddress.Loopback, is BindAddress.At -> false
        }

    /** Leaves the port's IPv4 half free: a wildcard IPv6 socket takes IPv4 datagrams too unless it is told not to (`net.ipv6.bindv6only`). */
    private fun setV6Only(fd: Int) {
        memScoped {
            val v = alloc<IntVar>()
            v.value = 1
            setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, v.ptr, sizeOf<IntVar>().convert())
        }
    }

    /**
     * `SO_REUSEADDR` is **multicast-only** — set it in [bindMulticast] and nowhere else. This is the
     * contract the public [UdpSocket.bindMulticast] KDoc states, and what the JVM actual already does.
     *
     * On Linux it must never touch a *unicast* socket. Unlike Darwin (where `SO_REUSEADDR` alone still
     * refuses a duplicate unicast bind), Linux relaxes the duplicate-bind check for UDP, and two
     * consequences follow — both measured on 6.18 x86_64 and 6.18 aarch64, with the plain arm as control:
     *
     *  1. a second socket can bind an addr:port a first already holds (plain bind: `EADDRINUSE`), and
     *     the **later** binder then receives the unicast datagrams — the original owner goes silent;
     *  2. `bind(port = 0)` will hand out an **already-allocated ephemeral port**: 5/5 runs collided
     *     within a few hundred binds, versus 0/5 without the option.
     *
     * Together that is a live wedge on a busy host: a QUIC server binds port 0, an unrelated socket is
     * handed the same port, and the server never sees the client's Initial — the client observes total
     * silence and dies at its idle timeout. UDP has no `TIME_WAIT`, so a unicast bind gains nothing from
     * the option in exchange. Guarded by `LinuxUdpBindConformanceTests`.
     */
    private fun setReuseAddr(fd: Int) {
        memScoped {
            val v = alloc<IntVar>()
            v.value = 1
            setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, v.ptr, sizeOf<IntVar>().convert())
        }
    }

    private fun setReusePort(fd: Int) {
        memScoped {
            val v = alloc<IntVar>()
            v.value = 1
            setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, v.ptr, sizeOf<IntVar>().convert())
        }
    }

    private fun bindTo(
        fd: Int,
        local: LinuxEndpoint,
    ) {
        memScoped {
            val addr = alloc<sockaddr_storage>()
            val len = local.writeSockaddr(addr)
            if (socket_bind(fd, addr.ptr.reinterpret(), len) != 0) throw UdpBindException(local.asBindTo(), bindErrnoToError())
        }
    }

    private fun localAddressOf(fd: Int): SocketAddress? =
        memScoped {
            val addr = alloc<sockaddr_storage>()
            val len = alloc<socklen_tVar>()
            len.value = sizeOf<sockaddr_storage>().convert()
            if (socket_getsockname(fd, addr.ptr.reinterpret(), len.ptr) != 0) {
                return@memScoped null
            }
            sockaddrToLinuxSocketAddress(addr.ptr.reinterpret<sockaddr>())
        }

    /**
     * The endpoint a bind to [this] opens. The wildcard is the IPv4 one, as it always was here: a family-matched socket whose
     * local address a conformance suite's `127.0.0.1` binds report as IPv4; [unspecified] is the wildcard a connect's family takes.
     */
    private fun BindTo.toEndpoint(unspecified: IpAddress = WILDCARD_V4): LinuxEndpoint {
        val number =
            when (val p = port) {
                LocalPort.Ephemeral -> 0
                is LocalPort.At -> p.port.number
            }
        return when (val wanted = address) {
            is BindAddress.AnyAddress ->
                when (wanted.stack) {
                    Stack.Dual -> LinuxEndpoint(unspecified, number)
                    Stack.V4Only -> LinuxEndpoint(WILDCARD_V4, number)
                    Stack.V6Only -> LinuxEndpoint(WILDCARD_V6, number)
                }
            is BindAddress.Loopback ->
                LinuxEndpoint(
                    if (wanted.family ==
                        IpFamily.V4
                    ) {
                        IpAddress.LoopbackV4
                    } else {
                        IpAddress.LoopbackV6
                    },
                    number,
                )
            is BindAddress.At -> LinuxEndpoint(boundAt(wanted.address), number)
        }
    }

    private val WILDCARD_V4: IpAddress = IpAddress.V4(0)
    private val WILDCARD_V6: IpAddress = IpAddress.V6(0L, 0L)
}

/** Linux native: the epoll engine, over the config's factory (which must give native memory: the engine refuses one that does not). */
internal actual fun engineOfThisHost(factory: com.ditchoom.buffer.BufferFactory): EngineFound =
    readyWith(PosixDatagramEngine(factory), factory)

internal actual suspend fun prepareLinkOpen() = Unit
