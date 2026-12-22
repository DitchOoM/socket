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
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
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
    ): AnyPeerDatagramChannel {
        // receiveBufferSize and bufferFactory are ignored on Node: `dgram` delivers each datagram as its
        // own Node Buffer (copied out in NodeDatagramChannelCore), so there is no staging buffer to size
        // or allocate from an injected factory.
        ensureNode()
        val localHost = at.hostText()
        val localPort = at.port.number()
        return createDgramSocket(if (isIpv6(localHost)) UDP6 else UDP4).closedIfSetupFails {
            awaitBind(this, localPort, localHost) { UdpBindException(at, nodeBindError(it)) }
            // Addressed by construction: the wrapper reads socket.address() (non-null once bound) eagerly.
            AnyPeerNodeDatagramChannel(this)
        }
    }

    @InternalSocketApi
    actual suspend fun connect(
        to: Dial.HostPort,
        from: BindTo,
        receiveBufferSize: ByteCount,
        bufferFactory: BufferFactory,
    ): OnePeerDatagramChannel {
        ensureNode()
        // Resolve the peer out of band (numeric literal → no DNS), then pin it as the channel's fixed
        // peer. The socket family follows the resolved remote, so a v6 peer opens a udp6 socket.
        val peer = resolve(to.host, to.port)
        return createDgramSocket(if (peer.ip.family == IpFamily.V6) UDP6 else UDP4).closedIfSetupFails {
            // A refusal at the bind step of a connect is a refused connect: typed the same way.
            awaitBind(this, from.port.number(), from.hostText()) { UdpConnectException(nodeConnectError(it)) }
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
        return createDgramMulticastSocket(if (v6) UDP6 else UDP4).closedIfSetupFails {
            awaitBind(this, port.number(), null) {
                UdpBindException(BindTo.at(IpAddress(if (v6) WILDCARD_V6 else WILDCARD_V4), port), nodeBindError(it))
            }
            val base = AnyPeerNodeDatagramChannel(this)
            MulticastNodeDatagramChannel(this, base, ipv6 = v6)
        }
    }

    actual suspend fun resolve(
        host: Host,
        port: Port,
    ): SocketAddress {
        ensureNode()
        return NodeSocketAddressResolver.resolve(host, port)
    }

    private const val UDP4 = "udp4"
    private const val UDP6 = "udp6"

    // What `dgram` binds when it is given no address.
    private const val WILDCARD_V4 = "0.0.0.0"
    private const val WILDCARD_V6 = "::"

    private fun isIpv6(host: String?): Boolean = host != null && host.contains(':')

    private fun LocalPort.number(): Int =
        when (this) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> port.number
        }

    /** The address text `dgram` binds, or null for the wildcard it picks when given none (IPv4 first, which a dual-stack bind keeps). */
    private fun BindTo.hostText(): String? =
        when (val wanted = address) {
            is BindAddress.AnyAddress ->
                when (wanted.stack) {
                    Stack.Dual -> null
                    Stack.V4Only -> WILDCARD_V4
                    Stack.V6Only -> WILDCARD_V6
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
    address: String?,
    // The bind is the first step of `connect` as well as the whole of `bind`, and each reports a
    // refusal in its own sealed type.
    refusal: (error: Any?) -> Throwable,
) = suspendCancellableCoroutine { cont ->
    socket.on("error") { error ->
        if (!cont.isCompleted) cont.resumeWithException(refusal(error))
    }
    val onBound: () -> Unit = {
        if (!cont.isCompleted) {
            socket.removeAllListeners() // drop the temp error listener; the channel re-registers its own
            cont.resume(Unit)
        }
    }
    if (address != null) socket.bind(port, address, onBound) else socket.bind(port, onBound)
}

/** Await a `dgram` connect to the (already-resolved, numeric) peer. */
private suspend fun awaitConnect(
    socket: DgramSocket,
    port: Int,
    address: String,
) = suspendCancellableCoroutine { cont ->
    socket.on("error") { error ->
        if (!cont.isCompleted) cont.resumeWithException(UdpConnectException(nodeConnectError(error)))
    }
    socket.connect(port, address) {
        if (!cont.isCompleted) {
            socket.removeAllListeners()
            cont.resume(Unit)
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
        else -> UdpConnectError.Transport(NodeConnectFailure(error.toString()))
    }

/** Carrier for a `dgram` connect error that is not one of the recognised POSIX conditions. */
internal class NodeConnectFailure(
    message: String,
) : RuntimeException(message)

/**
 * Classify a `dgram` bind fault onto [UdpBindError] by the errno *name* Node reports — the same table
 * as [bindErrnoToError] on the POSIX backends, by name rather than number.
 */
private fun nodeBindError(error: Any?): UdpBindError =
    when (error.asDynamic().code as? String) {
        "EADDRINUSE" -> UdpBindError.AddressInUse(ERRNO_NOT_SURFACED)
        "EADDRNOTAVAIL" -> UdpBindError.LocalAddressUnavailable(ERRNO_NOT_SURFACED)
        "EACCES", "EPERM" -> UdpBindError.NotPermitted(ERRNO_NOT_SURFACED)
        "EMFILE", "ENFILE", "ENOBUFS", "ENOMEM" -> UdpBindError.SocketUnavailable(ERRNO_NOT_SURFACED)
        else -> UdpBindError.Transport(NodeBindFailure(error.toString()))
    }

/** Carrier for a `dgram` bind error that is not one of the recognised POSIX conditions. */
internal class NodeBindFailure(
    message: String,
) : RuntimeException(message)

/** The browser and Node open `UdpSocket` over the platform's own API: there is no datagram engine, so `openDatagramLink` answers `NoDatagramEngine`. */
@OptIn(InternalDatagramLoopApi::class)
internal actual fun engineOfThisHost(factory: com.ditchoom.buffer.BufferFactory): EngineFound =
    EngineFound.Unavailable(if (isNode()) NoEngine.Node else NoEngine.Browser)
