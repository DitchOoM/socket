@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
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
import com.ditchoom.buffer.Default
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.UdpNotOpened
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.close
import com.ditchoom.transport.notPut
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The Node default. Note that `dgram` delivers each datagram as its own Node `Buffer` (copied out in
 * [NodeDatagramChannelCore]), so — like [receiveBufferSize] — an injected [BufferFactory] has no staging
 * buffer to allocate and is not consulted; this value only satisfies the common default.
 */
internal actual val defaultDatagramBufferFactory: BufferFactory = BufferFactory.Default

/**
 * Node.js [UdpSocket] over `dgram` (RFC Phase 4). The single JS target also compiles for the browser,
 * which has no raw UDP — so, exactly like root `:socket`'s TCP, every entry point throws
 * [UnsupportedOperationException] in the browser and only Node reaches `dgram` / `dns`.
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
        // receiveBufferSize and bufferFactory are ignored on Node: `dgram` delivers each datagram as its
        // own Node Buffer (copied out in NodeDatagramChannelCore), so there is no staging buffer to size
        // or allocate from an injected factory.
        ensureNode()
        // `dgram` has no option for a network.
        if (binding is NetworkBinding.To) throw notPut(at.asDialed(), NetworkRefusal.CannotChoose)
        val port = at.port.number()
        if (at.dgramKind() != DgramKind.Dual) return bound(at, at.dgramKind(), port, at.hostText())
        return try {
            bindBothFamilies(at, port)
        } catch (refused: UdpBindException) {
            // A host without IPv6 has no socket of both families: the IPv4 one takes every datagram there is.
            if (refused.error !is UdpBindError.LocalAddressUnavailable) throw refused
            bound(at, DgramKind.V4, port, WILDCARD_V4)
        }
    }

    /**
     * One socket for both families: `udp6` on `::`. On Darwin it does not own the port's IPv4 half, so the port is taken from the IPv4
     * table first ([drawDualStackPort]); Linux and Windows refuse a port either half of which is held.
     */
    private suspend fun bindBothFamilies(
        at: BindTo,
        port: Int,
    ): AnyPeerDatagramChannel {
        if (nodePlatform() != "darwin") return bound(at, DgramKind.Dual, port, WILDCARD_V6)
        val drawn =
            drawDualStackPort(
                port,
                probe = { asked ->
                    val held = bound(at, DgramKind.V4, asked, WILDCARD_V4)
                    held.close()
                    held.localAddress.port.number
                },
                bind = { PortDraw.Bound(bound(at, DgramKind.Dual, it, WILDCARD_V6)) },
            )
        return (drawn as? PortDraw.Bound)?.value ?: throw UdpBindException(at, UdpBindError.AddressInUse(ERRNO_NOT_SURFACED))
    }

    private suspend fun bound(
        at: BindTo,
        kind: DgramKind,
        port: Int,
        host: String,
    ): AnyPeerDatagramChannel =
        createDgramSocket(kind).closedIfSetupFails {
            awaitBind(this, port, host) { UdpBindException(at, nodeBindError(it)) }
            // Addressed by construction: the wrapper reads socket.address() (non-null once bound) eagerly.
            AnyPeerNodeDatagramChannel(this)
        }

    @InternalSocketApi
    actual suspend fun connect(
        to: Dial.HostPort,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
        binding: NetworkBinding,
    ): OnePeerDatagramChannel {
        ensureNode()
        if (binding is NetworkBinding.To) throw notPut(Dialed.Target(to), NetworkRefusal.CannotChoose)
        // Resolve the peer out of band (numeric literal → no DNS), then pin it as the channel's fixed
        // peer. The socket family follows the resolved remote, so a v6 peer opens a udp6 socket.
        val peer = NodeSocketAddressResolver.resolve(to.host, to.port)
        val sixes = peer.ip.family == IpFamily.V6
        val wildcard = if (sixes) WILDCARD_V6 else WILDCARD_V4
        val host = if (from.dgramKind() == DgramKind.Dual) wildcard else from.hostText()
        return createDgramSocket(if (sixes) DgramKind.V6 else DgramKind.V4).closedIfSetupFails {
            // A refusal at the bind step of a connect is a refused connect: typed the same way.
            awaitBind(this, from.port.number(), host) { UdpConnectException(nodeConnectError(it)) }
            awaitConnect(this, peer.port.number, peer.ip.toString())
            OnePeerNodeDatagramChannel(this, peer)
        }
    }

    @InternalSocketApi
    actual suspend fun bindMulticast(
        port: LocalPort,
        family: IpFamily,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): MulticastDatagramChannel {
        ensureNode()
        val v6 = family == IpFamily.V6
        // reuseAddr:true is the multicast-listener arrangement (several receivers share the group port).
        // Bind the wildcard of the family so joined groups on any interface are received.
        return createDgramSocket(if (v6) DgramKind.V6 else DgramKind.V4, shared = true).closedIfSetupFails {
            awaitBind(this, port.number(), if (v6) WILDCARD_V6 else WILDCARD_V4) {
                UdpBindException(BindTo.at(IpAddress(if (v6) WILDCARD_V6 else WILDCARD_V4), port), nodeBindError(it))
            }
            val base = AnyPeerNodeDatagramChannel(this)
            MulticastNodeDatagramChannel(this, base, ipv6 = v6)
        }
    }

    actual suspend fun resolve(
        host: Host,
        port: Port,
    ): Outcome<SocketAddress, UdpNotOpened> =
        if (isNode()) {
            lookedUp(host, port) {
                NodeSocketAddressResolver.resolve(host, port)
            }
        } else {
            withoutLookup(host, port)
        }

    private const val WILDCARD_V4 = "0.0.0.0"
    private const val WILDCARD_V6 = "::"

    /** The socket a bind to this address opens. */
    private fun BindTo.dgramKind(): DgramKind =
        when (val wanted = address) {
            is BindAddress.AnyAddress ->
                when (wanted.stack) {
                    Stack.Dual -> DgramKind.Dual
                    Stack.V4Only -> DgramKind.V4
                    Stack.V6Only -> DgramKind.V6
                }
            is BindAddress.Loopback -> if (wanted.family == IpFamily.V6) DgramKind.V6 else DgramKind.V4
            is BindAddress.At -> if (wanted.address.family == IpFamily.V6) DgramKind.V6 else DgramKind.V4
        }

    private fun LocalPort.number(): Int =
        when (this) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> port.number
        }

    /** The address text `dgram` binds. */
    private fun BindTo.hostText(): String =
        when (val wanted = address) {
            is BindAddress.AnyAddress ->
                when (wanted.stack) {
                    Stack.V4Only -> WILDCARD_V4
                    Stack.Dual, Stack.V6Only -> WILDCARD_V6
                }
            is BindAddress.Loopback ->
                if (wanted.family ==
                    IpFamily.V4
                ) {
                    IpAddress.LoopbackV4.toString()
                } else {
                    IpAddress.LoopbackV6.toString()
                }
            is BindAddress.At -> wanted.address.toString()
        }

    private fun ensureNode() {
        if (!isNode()) throw UnsupportedOperationException("UDP is not supported in the browser")
    }
}

/** Node iff there is no `window` global (mirrors root `:socket`'s `Socket.kt` detection). */
private fun isNode(): Boolean = js("global.window") == null

/**
 * Turns a freshly created `dgram` socket into the [setup] result, and closes the socket if anything in
 * between is refused — so a refusal propagates with nothing left behind.
 *
 * A `dgram` socket owns a libuv `udp` handle and its descriptor from `createSocket()`, before it is
 * bindable, connectable or wrappable, and every step after that can be refused: the bind (an endpoint
 * another socket holds, an address of the wrong family, a privileged port), the connect, the wrapper's
 * eager `socket.address()`. Node will not clean up after the refusal either — `dgram.js` carries a
 * literal `// Todo: close?` where it abandons the socket on a failed bind — so without this guard the
 * socket stayed open for the life of the process. Measured on Node v24.10.0 / macOS arm64, 32 refusals
 * of each kind, counted as `dgram.Socket` handles in `process._getActiveHandles()` (a count that tracks
 * `lsof -nP -a -p <pid> -i UDP` one for one):
 *
 * | refused at | leaked descriptors, unguarded | with this guard |
 * |---|---|---|
 * | `bind`, endpoint held | 32 of 32 | 0 |
 * | `bind` inside `connect` | 32 of 32 | 0 |
 * | `connect`, after its bind | 32 of 32 | 0 |
 * | `bindMulticast`, port held | 32 of 32 | 0 |
 *
 * **Why a plain `catch` is where the close belongs, given `dgram`'s two failure shapes.** A refusal
 * reaches us either as an `'error'` event a turn or more after the call (`EADDRINUSE`, `EACCES`,
 * `EINVAL`) or as a synchronous throw out of the `dgram` call itself (`ERR_SOCKET_BAD_PORT`) — but both
 * are funnelled through the same continuation: the event listener resumes it with the exception, and a
 * synchronous throw propagates out of the `suspendCancellableCoroutine` block. Neither can arrive after
 * the suspending call has already returned, so there is no error to observe outside this region and no
 * flag to carry. A cancellation lands here too, and closes the socket the same way — which the abandoned
 * version never did.
 *
 * `close()` is legal on a socket whose bind was refused (Node's `healthCheck` gates on the handle
 * existing, not on the bind state) and libuv releases the descriptor *inside* the `close()` call, not on
 * its callback — so nothing here waits. The temporary
 * `'error'` listener [awaitBind] / [awaitConnect] leave registered is deliberately not removed: it
 * swallows anything the close stirs up, where a socket with no `'error'` listener would take the process
 * down with an unhandled event.
 *
 * The other three actuals do the same: the JVM/Android one closes the channel, the Linux one
 * `close(fd)`s on either refusal, the Apple one cancels the `NWConnection`.
 */
private inline fun <T> DgramSocket.closedIfSetupFails(setup: DgramSocket.() -> T): T {
    try {
        return setup()
    } catch (refusal: Throwable) {
        try {
            close { }
        } catch (closeFailure: Throwable) {
            refusal.addSuppressed(closeFailure)
        }
        throw refusal
    }
}

/** Await a `dgram` bind: register a one-shot error listener, resolve on the `listening` callback. */
private suspend fun awaitBind(
    socket: DgramSocket,
    port: Int,
    address: String,
    // The bind is the first step of `connect` as well as the whole of `bind`, and each reports a
    // refusal in its own sealed type.
    refusal: (error: Any?) -> Throwable,
) = suspendCancellableCoroutine { cont ->
    socket.on("error") { error ->
        if (!cont.isCompleted) cont.resumeWithException(refusal(error))
    }
    val onBound: () -> Unit = {
        if (!cont.isCompleted) {
            socket.widenSendBuffer()
            socket.removeAllListeners() // drop the temp error listener; the channel re-registers its own
            cont.resume(Unit)
        }
    }
    socket.bind(port, address, onBound)
}

/**
 * Raises the send buffer to the UDP payload ceiling where the system's own is smaller (Darwin's 9216 bytes), so that a datagram of the
 * `maxPayload` this module advertises can go. Linux's own is larger already.
 */
internal fun DgramSocket.widenSendBuffer() {
    val wanted = MAX_UDP_DATAGRAM_SIZE.inWholeBytes.toInt()
    // Best effort, as on the other engines: the smaller buffer stays, and an oversized send says so.
    val _ = runCatching { if (getSendBufferSize() < wanted) setSendBufferSize(wanted) }
}

/** Await a `dgram` connect to the (already-resolved, numeric) peer. */
internal suspend fun awaitConnect(
    socket: DgramSocket,
    port: Int,
    address: String,
) = suspendCancellableCoroutine { cont ->
    socket.on("error") { error ->
        if (!cont.isCompleted) cont.resumeWithException(UdpConnectException(nodeConnectError(error)))
    }
    socket.connect(port, address) { error ->
        if (!cont.isCompleted) {
            if (error == null) {
                socket.removeAllListeners()
                cont.resume(Unit)
            } else {
                cont.resumeWithException(UdpConnectException(nodeConnectError(error)))
            }
        }
    }
}

/**
 * Classify a `dgram` connect fault onto [UdpConnectError] by the errno *name* Node reports —
 * the same table as [connectErrnoToError] on the POSIX backends, by name rather than number, so a
 * consumer's branch on the member is the same on every backend. An unrecognised name keeps the
 * original error as [UdpConnectError.Transport]'s cause rather than flattening it into a message.
 */
private fun nodeConnectError(error: Any?): UdpConnectError =
    when (error.asDynamic().code as? String) {
        "EADDRINUSE" -> UdpConnectError.AddressInUse(ERRNO_NOT_SURFACED)
        "EADDRNOTAVAIL" -> UdpConnectError.LocalAddressUnavailable(ERRNO_NOT_SURFACED)
        "EHOSTUNREACH", "ENETUNREACH", "ENETDOWN", "EHOSTDOWN", "EAFNOSUPPORT" -> UdpConnectError.Unreachable(ERRNO_NOT_SURFACED)
        "EACCES", "EPERM" -> UdpConnectError.NotPermitted(ERRNO_NOT_SURFACED)
        "EMFILE", "ENFILE", "ENOBUFS", "ENOMEM" -> UdpConnectError.SocketUnavailable(ERRNO_NOT_SURFACED)
        else -> UdpConnectError.Transport(NodeConnectFailure(error.toString(), nodeCodeOf(error)))
    }

/** Carrier for a `dgram` connect error that is not one of the recognised POSIX conditions. */
internal class NodeConnectFailure(
    message: String,
    override val code: PlatformCode.Node,
) : RuntimeException(message),
    CarriesPlatformCode

/**
 * Classify a `dgram` bind fault onto [UdpBindError] by the errno *name* Node reports — the same table
 * as [bindErrnoToError] on the POSIX backends, by name rather than number.
 */
private fun nodeBindError(error: Any?): UdpBindError =
    when (error.asDynamic().code as? String) {
        "EADDRINUSE" -> UdpBindError.AddressInUse(ERRNO_NOT_SURFACED)
        "EADDRNOTAVAIL", "EAFNOSUPPORT" -> UdpBindError.LocalAddressUnavailable(ERRNO_NOT_SURFACED)
        "EACCES", "EPERM" -> UdpBindError.NotPermitted(ERRNO_NOT_SURFACED)
        "EMFILE", "ENFILE", "ENOBUFS", "ENOMEM" -> UdpBindError.SocketUnavailable(ERRNO_NOT_SURFACED)
        else -> UdpBindError.Transport(NodeBindFailure(error.toString(), nodeCodeOf(error)))
    }

/** Carrier for a `dgram` bind error that is not one of the recognised POSIX conditions. */
internal class NodeBindFailure(
    message: String,
    override val code: PlatformCode.Node,
) : RuntimeException(message),
    CarriesPlatformCode

/** The browser and Node open `UdpSocket` over the platform's own API: there is no datagram engine, so `openDatagramLink` answers `NoDatagramEngine`. */
internal actual fun engineOfThisHost(factory: com.ditchoom.buffer.BufferFactory): EngineFound =
    EngineFound.Unavailable(if (isNode()) NoEngine.Node else NoEngine.Browser)

internal actual suspend fun prepareLinkOpen() = Unit
