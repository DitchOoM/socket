@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.wrapNodeBuffer
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.Unclaimed
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramSendError
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.permissionRefusalOf
import com.ditchoom.io.datagram.receive
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.SocketGone
import com.ditchoom.transport.datagram.TellsWhenGone
import com.ditchoom.transport.datagram.close
import org.khronos.webgl.Uint8Array

/** 65535 − 8 (UDP header) − 20 (IPv4 header). Large enough that no real datagram is truncated. */
private val MAX_UDP_PAYLOAD: ByteCount = 65507.bytes

/** What a waiting datagram counts beside its bytes, so that empty ones are bounded too: what Linux charges a socket's buffer for the smallest. */
private const val DATAGRAM_CHARGE = 768

/** Datagrams Node may hold between the caller and the wire before a send is dropped as full. */
private const val MAX_IN_FLIGHT = 128

/**
 * Shared Node.js datagram machinery over a `dgram.Socket` — the RFC Phase 4 net-new actual (nothing to
 * lift; `dgram` is the only backend with no quiche ancestor). Cleaned to the public datagram shape:
 *
 * - **per-packet source exposed** — the `message` event carries `rinfo`, surfaced as [Datagram.peer].
 * - **event → suspend bridge** — inbound datagrams wait in an [Unclaimed]; [receive] drains it. Node reads its socket whether or not anybody
 *   receives, so what the kernel's receive buffer bounds on the other platforms is bounded here, by the same size: past it a new datagram is
 *   dropped and counted ([droppedUnread]). A cancelled
 *   [receive] (e.g. a `withTimeout` expiry) closes nothing and loses nothing: the datagram that woke it is the next
 *   receive's, matching the JVM/native cancel≠close contract.
 * - **control plane at the Node ceiling (§7.1 Node row)** — `dgram` exposes only `setTTL`, so
 *   [capabilities] advertises `hopLimitSend` alone; every other send field is a no-op and every
 *   read-side field degrades to its §7.2 typed absent state ([Ecn.Unknown] / [HopLimit.Unknown] /
 *   [LocalAddress.Unknown]).
 *
 * Not thread-safe (Node is single-threaded anyway); confine [receive] and sends each to one coroutine,
 * per [DatagramChannel]'s contract. The addressing mode is fixed at construction by the final wrapper —
 * [OnePeerNodeDatagramChannel] (send targets the `dgram` connected peer) or
 * [AnyPeerNodeDatagramChannel] (every send names its destination) — so a destination-less send on an
 * unconnected socket is unrepresentable, not a runtime error.
 */
@ExperimentalDatagramApi
internal abstract class NodeDatagramChannelCore(
    protected val socket: DgramSocket,
) : TellsWhenGone {
    private var closed = false

    override val gone = SocketGone()

    private val incoming = Unclaimed<Arrival>()

    /** The socket's own receive buffer, which is what may wait here. */
    private val room = socket.getRecvBufferSize()

    /** What the datagrams in [incoming] count together. */
    private var waiting = 0

    /** Datagrams dropped because as much as [room] waited for a receive. */
    var droppedUnread = 0L
        private set

    private val lender = DatagramLender()

    /** What a receive answers once the channel is closed: a close of ours, or the word that the system took the socket. */
    private var closedResult = DatagramReceipt.Closed()

    val isOpen: Boolean get() = !closed

    /** Raw UDP: a datagram may be lost, reordered or duplicated. */
    val delivery: DatagramDelivery = DatagramDelivery.Raw

    /** The classic UDP payload ceiling (65535 − 8 UDP − 20 IP). Path-MTU/PMTUD is a consumer concern. */
    val maxPayload: ByteCount = MAX_UDP_PAYLOAD

    // Node `dgram` exposes exactly one control-plane knob: setTTL. No ECN/DSCP/DF send, no recv cmsg
    // (§7.1 Node column). Everything else degrades correctly per §7.2.
    val capabilities: DatagramCapabilities =
        DatagramCapabilities {
            present(DatagramCapability.HopLimitSend) // dgram.setTTL
            // `dgram.send` takes a JS Uint8Array: there is no native-address concept to require, so SendBuffers stays AnyBuffer.
        }

    init {
        socket.on("message") { msg, rinfo ->
            // Port 0 is no address a caller could answer: passed over, as on the other platforms.
            if (!closed && rinfo.port != 0) {
                absentPeer.landed()
                if (waiting < room) {
                    val payload = PlatformBuffer.wrapNodeBuffer(msg)
                    val arrival =
                        Arrival(
                            payload,
                            SocketAddress(IpAddress(rinfo.address).unmapped(), Port(rinfo.port)),
                            msg.length + DATAGRAM_CHARGE,
                        )
                    waiting += arrival.counts
                    incoming.offer(arrival)
                } else {
                    droppedUnread++
                }
            }
        }
        // Node raises what a read met as `error` and reads on. An ICMP answer to an earlier send is word of the path, not of the socket:
        // the next send tells it. The socket reads on after any error; only one that says that it is gone ends the channel, so a parked receive()
        // observes Closed rather than hanging.
        socket.on("error") { error ->
            when (val says = nodeRefusal("${error.asDynamic().code}").onARead()) {
                is ReadSays.Notice -> if (says.why is DatagramRefusal.PeerRefusal.Unreachable) absentPeer.heard()
                is ReadSays.NotNow -> Unit
                is ReadSays.Ends -> {
                    // Said before the close, which wakes a parked receive: it answers with the reason.
                    if (says.refusal == DatagramRefusal.LinkRefusal.Broken.Aborted) {
                        closedResult = DatagramReceipt.Closed(LinkFailures.takenByOs)
                    }
                    close()
                }
            }
        }
    }

    // setTTL is socket-wide (there is no per-datagram ancillary send path on Node), so apply only on
    // change to avoid a redundant syscall on every send. A send that asks for none gets the system's own back, which Node cannot
    // read: its documented default.
    private val systemTtl = if (nodePlatform() == "win32") 128 else 64
    private var appliedTtl = systemTtl

    private fun applyControlPlane(options: DatagramSendOptions) {
        // Only hopLimit is honored (DatagramCapability.HopLimitSend). ECN/DSCP/DF/source are advisory or
        // correctness-critical caps Node lacks (advertised absent) — a documented no-op here, never a
        // silent wrong value.
        val ttl = options.hopLimit.hopsOr(systemTtl)
        if (ttl in 1..255 && ttl != appliedTtl) {
            socket.setTTL(ttl)
            appliedTtl = ttl
        }
    }

    /** A datagram Node delivered, waiting for a receive: the wrapped Node Buffer (no copy), its source, and what it [counts] of the room. */
    private class Arrival(
        val payload: PlatformBuffer,
        val peer: SocketAddress,
        val counts: Int,
    )

    val inARow = InlineRun()

    suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        if (closed) return closedResult
        return incoming.next(
            got = {
                waiting -= it.counts
                lender.lend(it.payload, it.peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
            },
            over = { closedResult },
        )
    }

    /**
     * What the network said about an earlier datagram to the one peer of a connected socket, told to the next send: the kernel's own way with a connected socket (an ICMP
     * unreachable is reported on the send after it).
     */
    private val absentPeer = AbsentPeer()

    /** Sends handed to Node whose callback has not come yet; a send past [MAX_IN_FLIGHT] is dropped as full. */
    private var inFlight = 0

    /**
     * Shared send path: [target] is the wire destination for the any-peer wrapper, or `null` for the one-peer wrapper (the
     * destination-less `dgram.send` overload routes to the connected peer). Never waits.
     */
    protected fun sendPayload(
        payload: ReadBuffer,
        target: SocketAddress?,
        options: DatagramSendOptions,
    ): DatagramSend {
        if (closed) return DatagramSend.Dropped.Closed
        val length = payload.remaining()
        // Parity guard: Node reports EMSGSIZE only after the async callback, and only for some sizes; the same condition reports
        // the same drop on every backend.
        if (length.bytes > maxPayload) return DatagramSend.Dropped.TooBig
        if (absentPeer.take() == AbsentPeer.Word.CannotBeReached) return DatagramSend.Dropped.Unreachable
        if (inFlight >= MAX_IN_FLIGHT) return DatagramSend.Dropped.Full
        applyControlPlane(options)
        // Node keeps the message until its callback fires (inline when the kernel takes the datagram at once, later when the socket
        // was full), and a send that does not wait cannot hold the caller's buffer that long. The one copy is the platform
        // boundary: asUint8Array() views the remaining bytes without consuming them, and the copy is the datagram Node owns.
        val msg = Uint8Array(payload.asUint8Array())
        inFlight++
        val callback: (Any?) -> Unit = { error ->
            inFlight--
            if (error != null) {
                when (nodeSendError(error, length)) {
                    // Told to the next send only where that one goes to the same peer.
                    is DatagramSendError.Unreachable, DatagramSendError.PortUnreachable ->
                        if (target == null) absentPeer.heard()
                    // The datagram was taken and then lost, as any datagram may be.
                    else -> Unit
                }
            }
        }
        if (target != null) {
            socket.send(msg, 0, length, target.port.number, targetText(target.ip), callback)
        } else {
            // One-peer wrapper only, by construction: the base type cannot reach this path.
            socket.send(msg, 0, length, callback)
        }
        return DatagramSend.Sent
    }

    /** [ip] as this socket's family takes it. */
    protected open fun targetText(ip: IpAddress): String = ip.toString()

    fun close() {
        if (closed) return
        closed = true
        incoming.close() // a parked receive() answers Closed
        val _ = runCatching { socket.removeAllListeners() }
        // Node throws where the socket is closed already, and calls back nobody then.
        val _ = runCatching { socket.close { gone.tell() } }.onFailure { gone.tell() }
        val _ = runCatching { socket.unref() }
    }
}

/**
 * The **connected** (one fixed [peer]) Node channel — what `UdpSocket.connect()` returns. Sends have no
 * destination parameter; the destination-less `dgram.send` overload routes to the `connect()`ed peer.
 */
@ExperimentalDatagramApi
internal class OnePeerNodeDatagramChannel(
    socket: DgramSocket,
    override val peer: SocketAddress,
) : NodeDatagramChannelCore(socket),
    OnePeerDatagramChannel {
    // socket.address() throws if the socket is unbound — failing here IS the construct-time contract.
    override val localAddress: LocalAddress =
        LocalAddress.of(socket.address().let { SocketAddress(IpAddress(it.address), Port(it.port)) })

    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = sendPayload(payload, target = null, options)
}

/**
 * The **addressed** (many peers) Node channel — what `UdpSocket.bind()` returns. Every send names its
 * destination; [localAddress] is plainly non-null (a bound `dgram` socket always reports it).
 */
@ExperimentalDatagramApi
internal class AnyPeerNodeDatagramChannel(
    socket: DgramSocket,
) : NodeDatagramChannelCore(socket),
    AnyPeerDatagramChannel {
    // socket.address() throws if the socket is unbound — failing here IS the construct-time contract.
    override val localAddress: SocketAddress =
        socket.address().let { SocketAddress(IpAddress(it.address), Port(it.port)) }

    // An IPv6 socket reaches an IPv4 peer by its IPv4-mapped address; Node refuses the plain one.
    override fun targetText(ip: IpAddress): String =
        if (localAddress.ip is IpAddress.V6 && ip is IpAddress.V4) "::ffff:$ip" else ip.toString()

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = sendPayload(payload, to, options)
}

/** An IPv4 peer of an IPv6 socket is told as the IPv4 address it has. */
private fun IpAddress.unmapped(): IpAddress =
    if (this is IpAddress.V6 && hi == 0L && lo ushr 32 == 0xFFFFL) IpAddress.V4(lo.toInt()) else this

/**
 * Convert a `dgram.send` callback error into the typed [DatagramSendError] set.
 *
 * Node reports the POSIX condition as a string `code` on the error object. Reading that at the platform
 * boundary is a conversion, not stringly-typed error handling — the string dies here and a typed value
 * leaves. Anything unrecognized keeps the original error as the cause rather than being flattened into
 * a message.
 */
private fun nodeSendError(
    error: Any?,
    attempted: Int,
): DatagramSendError =
    when (error.asDynamic().code as? String) {
        "EMSGSIZE" -> DatagramSendError.TooLarge(attempted.bytes, MAX_UDP_PAYLOAD)
        // The same table as sendErrnoToError, by name: Node hands over the errno's name, never its number.
        "EHOSTUNREACH", "ENETUNREACH", "ENETDOWN", "EHOSTDOWN", "EAFNOSUPPORT",
        "ENOPROTOOPT", "EPROTO", "ENONET",
        -> DatagramSendError.Unreachable(ERRNO_NOT_SURFACED)
        "ECONNREFUSED" -> DatagramSendError.PortUnreachable
        "EACCES" -> permissionRefusalOf(accessDenied = true, errno = ERRNO_NOT_SURFACED)
        "EPERM" -> permissionRefusalOf(accessDenied = false, errno = ERRNO_NOT_SURFACED)
        "EAGAIN", "ENOBUFS", "ENOMEM" -> DatagramSendError.WouldBlock
        else -> DatagramSendError.Transport(NodeSendFailure(error.toString()))
    }

/** What an `error` event of a `dgram` socket says, in the link vocabulary, by the errno's [name]; Windows' are Winsock's under the same names. */
private fun nodeRefusal(name: String): DatagramRefusal =
    when (name) {
        // Windows reports the port unreachable as a reset.
        "ECONNREFUSED", "ECONNRESET" -> DatagramRefusal.PeerRefusal.Unreachable.Port
        "EHOSTUNREACH", "EHOSTDOWN", "ENONET" -> DatagramRefusal.PeerRefusal.Unreachable.Host
        "ENETUNREACH", "ENETDOWN" -> DatagramRefusal.PeerRefusal.Unreachable.Network
        "ENOPROTOOPT" -> DatagramRefusal.PeerRefusal.Unreachable.Protocol
        "EPROTO" -> DatagramRefusal.PeerRefusal.Unreachable.HeaderRefused
        "EMSGSIZE" -> DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
        "EACCES" -> DatagramRefusal.PeerRefusal.NotPermitted
        "EAGAIN" -> DatagramRefusal.NotNow.WouldBlock
        "ENOBUFS", "ENOMEM" -> DatagramRefusal.NotNow.NoBuffers
        "EBADF", "ENOTSOCK" -> DatagramRefusal.LinkRefusal.Closed
        "ECONNABORTED", "ENOTCONN", "ESHUTDOWN", "EPIPE" -> DatagramRefusal.LinkRefusal.Broken.Aborted
        else -> DatagramRefusal.LinkRefusal.Broken.Unnamed
    }

/** Carrier for a `dgram.send` error that is not one of the recognized POSIX conditions. */
internal class NodeSendFailure(
    message: String,
) : RuntimeException(message)
