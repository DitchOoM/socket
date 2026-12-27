package com.ditchoom.udp

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Stack
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.toInetSocketAddress
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel as NioChannel

/**
 * The JVM/Android default: [BufferFactory.Default] hands out a NIO-writable direct buffer (a
 * [com.ditchoom.buffer.BaseJvmBuffer] whose `byteBuffer` the channel receives into, and whose
 * `nativeAddress` downstream FFI reads) — the exact strategy [NioDatagramChannelCore] has always used.
 */
internal actual val defaultDatagramBufferFactory: BufferFactory = BufferPool.io

/**
 * JVM/Android [UdpSocket] over NIO [NioChannel]. Shared by both platforms via `commonJvmMain` (NIO is
 * identical on the JVM and on Android's ART).
 */
@ExperimentalDatagramApi
actual object UdpSocket {
    @InternalSocketApi
    actual suspend fun bind(
        at: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): AnyPeerDatagramChannel =
        offTheAndroidMainThread(onAbandoned = {
            it.close()
        }) { bindInPlace(at, receiveBufferSize, bufferFactory) }

    private fun bindInPlace(
        at: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): AnyPeerDatagramChannel {
        val wanted = at.address
        if (wanted is BindAddress.At) at.boundAt(wanted.address)
        if (wanted !is BindAddress.AnyAddress || wanted.stack != Stack.Dual) {
            return boundTo(at, at.toInetSocketAddress(), receiveBufferSize, bufferFactory)
        }
        // Wildcard: take the port from the IPv4 table first — see [wildcardPortOwnedForIpv4]. Only the
        // ephemeral case redraws, and only on a collision: the port IPv4 offered can be held in the IPv6
        // table, which nothing but the real bind discovers.
        val requested = at.port.number()
        repeat(if (requested == 0) MAX_WILDCARD_BIND_ATTEMPTS - 1 else 0) {
            try {
                return boundTo(at, wildcardAt(wildcardPortOwnedForIpv4(at, requested)), receiveBufferSize, bufferFactory)
            } catch (e: UdpBindException) {
                if (e.error !is UdpBindError.AddressInUse) throw e
            }
        }
        return boundTo(at, wildcardAt(wildcardPortOwnedForIpv4(at, requested)), receiveBufferSize, bufferFactory)
    }

    private fun wildcardAt(port: Int) = InetSocketAddress(WILDCARD, port)

    private fun LocalPort.number(): Int =
        when (this) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> port.number
        }

    private fun boundTo(
        at: BindTo,
        local: InetSocketAddress,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): AnyPeerDatagramChannel =
        typedBindFailure(at) {
            NioChannel.open().closedIfSetupFails {
                configureBlocking(false)
                bind(local)
                // An addressed channel's localAddress is non-null by construction ([DatagramChannel]'s contract):
                // if getsockname cannot report the bound address, fail fast HERE, before any channel exists.
                AnyPeerNioDatagramChannel(this, boundAddress(at), receiveBufferSize, bufferFactory)
            }
        }

    /** The address this bound channel reports, or a typed refusal when `getsockname` reports none. */
    private fun NioChannel.boundAddress(at: BindTo): InternedJvmSocketAddress =
        (localAddress as? InetSocketAddress)?.let { InternedJvmSocketAddress(it) }
            ?: throw UdpBindException(at, UdpBindError.SocketUnavailable(ERRNO_NOT_SURFACED))

    /** Runs a bind, reporting a refusal as [UdpBindException] — the JDK's own exception kept as its cause. */
    private inline fun <T> typedBindFailure(
        at: BindTo,
        bind: () -> T,
    ): T =
        try {
            familyRefusalsAsIo(bind)
        } catch (e: IOException) {
            throw UdpBindException(at, jvmBindErrorOf(e), e)
        }

    @InternalSocketApi
    actual suspend fun connect(
        to: Dial.HostPort,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): OnePeerDatagramChannel = connectPrepared(to, from, receiveBufferSize, bufferFactory) {}

    /**
     * [connect], with [pin] applied to the socket before it binds. On Android that is
     * `Network.bindSocket`, which routes the socket over one network whatever the default network is;
     * a pin that throws `IOException` fails the connect with a typed [UdpConnectException], like any
     * other refused step. JVM/Android only.
     */
    @InternalDatagramLoopApi
    @InternalSocketApi
    suspend fun connect(
        to: Dial.HostPort,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        pin: DatagramSocketPin,
    ): OnePeerDatagramChannel = connectPrepared(to, from, receiveBufferSize, bufferFactory) { pin.pin(socket()) }

    private suspend fun connectPrepared(
        to: Dial.HostPort,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        beforeBind: NioChannel.() -> Unit,
    ): OnePeerDatagramChannel {
        // Resolve the peer out of band (numeric literal → no DNS), then pin it as the channel's fixed
        // peer. A `connect()`ed UDP socket only receives from — and `write()`s to — this address.
        val peer = JvmSocketAddressResolver.resolve(to.host, to.port)
        // A refusal anywhere on the way — open, bind, connect — reports typed: the JDK's own
        // BindException / NoRouteToHostException / SocketException phrase is classified onto
        // UdpConnectError and kept as the cause, so a caller can branch on the reason on every backend.
        return offTheAndroidMainThread(onAbandoned = {
            it.close()
        }) { openConnected(peer, from, receiveBufferSize, bufferFactory, beforeBind) }
    }

    private fun openConnected(
        peer: SocketAddress,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        beforeBind: NioChannel.() -> Unit,
    ): OnePeerDatagramChannel =
        try {
            NioChannel.open().closedIfSetupFails {
                configureBlocking(false)
                beforeBind()
                familyRefusalsAsIo {
                    bind(from.toInetSocketAddress())
                    connect(peer.toInetSocketAddress())
                }
                // Connected mode reports the typed maybe-known LocalAddress (no fail-fast contract here).
                val local =
                    (localAddress as? InetSocketAddress)
                        ?.let { LocalAddress.of(InternedJvmSocketAddress(it)) } ?: LocalAddress.Unknown
                OnePeerNioDatagramChannel(this, peer, local, receiveBufferSize, bufferFactory)
            }
        } catch (e: IOException) {
            throw UdpConnectException(jvmConnectErrorOf(e), e)
        }

    @InternalSocketApi
    actual suspend fun bindMulticast(
        port: LocalPort,
        family: IpFamily,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): MulticastDatagramChannel {
        // Multicast needs a protocol-family-typed channel: DatagramChannel.join() throws on a channel
        // opened with the no-arg open(). SO_REUSEADDR lets multiple listeners share the port.
        val v6 = family == IpFamily.V6
        val at = BindTo.at(IpAddress(if (v6) WILDCARD_V6 else WILDCARD), port)
        return offTheAndroidMainThread(onAbandoned = { it.close() }) { openMulticast(v6, at, receiveBufferSize, bufferFactory) }
    }

    private fun openMulticast(
        v6: Boolean,
        at: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): MulticastDatagramChannel =
        typedBindFailure(at) {
            NioChannel.open(if (v6) StandardProtocolFamily.INET6 else StandardProtocolFamily.INET).closedIfSetupFails {
                configureBlocking(false)
                val local = at.toInetSocketAddress()
                bindShared(
                    port = local.port,
                    picked = pickedPortOfThisHost,
                    share = { setOption(StandardSocketOptions.SO_REUSEADDR, true) },
                    bind = { bind(local) },
                )
                // Same fail-fast-before-construction contract as bind(): multicast is an addressed channel.
                val base = AnyPeerNioDatagramChannel(this, boundAddress(at), receiveBufferSize, bufferFactory)
                MulticastNioDatagramChannel(this, base)
            }
        }

    actual suspend fun resolve(
        host: Host,
        port: Port,
    ): Outcome<SocketAddress> = lookedUp(host, port) { JvmSocketAddressResolver.resolve(host, port) }

    /**
     * Turns a freshly opened channel into the [setup] result, and closes the channel if anything in
     * between is refused — so a refusal propagates with nothing left behind.
     *
     * A UDP socket exists from `open()`, before it is bindable, connectable or wrappable, and every
     * step after that can be refused: the bind (an explicitly requested endpoint another socket holds),
     * the connect (a 4-tuple another socket holds), `getsockname` reporting no address. Without this
     * guard the channel would be abandoned where it stood, and with it the ephemeral port a successful
     * bind had already reserved: the descriptor stays allocated until a GC `Cleaner` happens to run,
     * which no failure path guarantees.
     *
     * The guard wraps construction too, so the addressed channels' fail-fast on an unreportable
     * `getsockname` needs no close of its own: it throws inside [setup] like any refused syscall.
     *
     * The other actuals do the same — the Linux one `close(fd)`s on either failure, the Apple one
     * cancels the `NWConnection`, the Node one closes its `dgram` socket.
     */
    private inline fun <T> NioChannel.closedIfSetupFails(setup: NioChannel.() -> T): T {
        try {
            return setup()
        } catch (t: Throwable) {
            try {
                close()
            } catch (closeFailure: Throwable) {
                t.addSuppressed(closeFailure)
            }
            throw t
        }
    }

    /**
     * The port a wildcard bind should use, chosen (or validated) through an **IPv4-only** socket first.
     *
     * `DatagramChannel.open()` takes no protocol family, so on a dual-stack host the JDK returns an
     * `AF_INET6` socket with `IPV6_V6ONLY` cleared and turns the `0.0.0.0` wildcard into `in6addr_any`
     * — one socket meant to serve both families (`udp46`). On BSD/Darwin it does not own the IPv4 half
     * of its port: a plain `AF_INET` socket may already hold `0.0.0.0:port`, the dual-stack bind
     * **still succeeds**, and every datagram addressed to `127.0.0.1:port` is delivered to the more
     * specific IPv4 socket: `socket(AF_INET)` bound to `0.0.0.0:P`, then `socket(AF_INET6, V6ONLY=0)`
     * bound to `[::]:P` — the second bind succeeds and reads nothing, while Linux refuses it outright.
     * The caller is handed a socket that is open, healthy, parked in `select()`, and permanently deaf
     * over IPv4, with no error anywhere.
     *
     * With an ephemeral port that is a lottery nobody can see: `bind(0)` picks from the IPv6 table, so
     * it can hand out a port whose IPv4 half belongs to an unrelated daemon (`homed`, `adb`, …). A QUIC
     * server bound that way never receives its client's Initial, the client PTO-retransmits for the
     * whole idle timeout and closes with `local: IdleTimeout`, and the server's trace is empty because
     * no connection was ever created.
     *
     * So the port comes from the IPv4 table before the real socket exists. `bind(0)` on an `AF_INET`
     * probe is handed a port that is free for IPv4 by definition; the probe is closed — UDP has no
     * `TIME_WAIT`, so the port is immediately rebindable — and the dual-stack socket takes it. An
     * explicitly requested port whose IPv4 half is taken fails here with the same
     * [UdpBindError.AddressInUse] Linux raises for the real bind, rather than succeeding into a deaf socket.
     *
     * The probe must come **first**: an `AF_INET` bind *after* a dual-stack bind on the same port is
     * refused, so probing afterwards would report a conflict with ourselves.
     */
    private fun wildcardPortOwnedForIpv4(
        at: BindTo,
        requestedPort: Int,
    ): Int =
        typedBindFailure(at) {
            NioChannel.open(StandardProtocolFamily.INET).closedIfSetupFails {
                bind(InetSocketAddress(WILDCARD, requestedPort))
                val port = (localAddress as InetSocketAddress).port
                close()
                port
            }
        }

    /** Bounded redraw for [bind]'s ephemeral wildcard case — see [wildcardPortOwnedForIpv4]. */
    private const val MAX_WILDCARD_BIND_ATTEMPTS = 8

    private const val WILDCARD = "0.0.0.0"
    private const val WILDCARD_V6 = "::"
}

/** JVM and Android: the native-first engine (qnet's batched calls where the host has the library, the JDK's channel where it does not, told once). */
@OptIn(InternalDatagramLoopApi::class)
internal actual fun engineOfThisHost(factory: com.ditchoom.buffer.BufferFactory): EngineFound =
    readyWith(NativeFirstDatagramEngine(factory), factory)
