package com.ditchoom.udp

import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceive
import com.ditchoom.io.datagram.receive
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.wrapNodeBuffer
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.io.datagram.LocalAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** 65535 − 8 (UDP header) − 20 (IPv4 header). Large enough that no real datagram is truncated. */
private val MAX_UDP_PAYLOAD: ByteCount = 65507.bytes

/**
 * Shared Node.js datagram machinery over a `dgram.Socket` — the RFC Phase 4 net-new actual (nothing to
 * lift; `dgram` is the only backend with no quiche ancestor). Cleaned to the public datagram shape:
 *
 * - **per-packet source exposed** — the `message` event carries `rinfo`, surfaced as [Datagram.peer].
 * - **event → suspend bridge** — inbound datagrams push into an UNLIMITED [Channel]; [receive] drains
 *   it. A cancelled [receive] (e.g. a `withTimeout` expiry) cancels the channel wait WITHOUT closing
 *   the socket, matching the JVM/native cancel≠close contract.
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
) : DatagramChannel {
    private var closed = false

    // UNLIMITED so a burst of `message` events never blocks the event loop; receive() drains in order.
    private val incoming = Channel<Arrival>(Channel.UNLIMITED)

    private val lender = DatagramLender()
    private val closedResult = DatagramReceive.Closed()

    override val isOpen: Boolean get() = !closed

    /** The classic UDP payload ceiling (65535 − 8 UDP − 20 IP). Path-MTU/PMTUD is a consumer concern. */
    override val maxWritableSize: ByteCount = MAX_UDP_PAYLOAD

    // Node `dgram` exposes exactly one control-plane knob: setTTL. No ECN/DSCP/DF send, no recv cmsg
    // (§7.1 Node column). Everything else degrades correctly per §7.2.
    override val capabilities: DatagramCapabilities =
        DatagramCapabilities {
            present(DatagramCapability.HopLimitSend) // dgram.setTTL
            // `dgram.send` takes a JS Uint8Array: there is no native-address concept to require, so SendBuffers stays AnyBuffer.
        }

    init {
        socket.on("message") { msg, rinfo ->
            if (!closed) {
                val payload = PlatformBuffer.wrapNodeBuffer(msg)
                incoming.trySend(Arrival(payload, SocketAddress(IpAddress(rinfo.address), Port(rinfo.port))))
            }
        }
        // A dgram socket `error` makes the channel unusable (ICMP unreachable on a connected socket,
        // bind/send faults). Tear down so a parked receive() observes Closed rather than hanging.
        socket.on("error") { _ -> close() }
    }

    // setTTL is socket-wide (there is no per-datagram ancillary send path on Node), so apply only on
    // change to avoid a redundant syscall on every send.
    private var appliedTtl = -1

    private fun applyControlPlane(options: DatagramSendOptions) {
        // Only hopLimit is honored (DatagramCapability.HopLimitSend). ECN/DSCP/DF/source are advisory or
        // correctness-critical caps Node lacks (advertised absent) — a documented no-op here, never a
        // silent wrong value.
        val ttl = options.hopLimit.hopsOr(-1)
        if (ttl in 1..255 && ttl != appliedTtl) {
            socket.setTTL(ttl)
            appliedTtl = ttl
        }
    }

    /** A datagram Node delivered, waiting for a receive: the wrapped Node Buffer (no copy) and its source. */
    private class Arrival(
        val payload: PlatformBuffer,
        val peer: SocketAddress,
    )

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        if (closed) return closedResult
        val arrival =
            try {
                incoming.receive()
            } catch (_: ClosedReceiveChannelException) {
                return closedResult
            }
        return lender.lend(arrival.payload, arrival.peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
    }

    /**
     * Shared send path: [target] is the wire destination for the addressed wrapper, or `null` for the
     * connected wrapper (the destination-less `dgram.send` overload routes to the connected peer).
     */
    protected suspend fun sendPayload(
        payload: ReadBuffer,
        target: SocketAddress?,
        options: DatagramSendOptions,
    ) {
        check(!closed) { "sink is closed" }
        applyControlPlane(options)
        // asUint8Array() views the remaining bytes without consuming them, so no slice() is
        // needed to honor send-does-not-consume — and taking one would be a leak: on a pooled payload
        // ReadBuffer.slice() returns a TrackedSlice holding a reference on the chunk, which this path
        // has nowhere to release, pinning one chunk out of the pool per send.
        val length = payload.remaining()
        // Parity guard: Node reports EMSGSIZE only after the async callback, and only for some sizes;
        // the same condition reports the same typed reason on every backend.
        if (length.bytes > maxWritableSize) throw DatagramSendException(DatagramSendError.TooLarge(length.bytes, maxWritableSize))
        val msg = payload.asUint8Array()
        // Node keeps `msg` (a view of the caller's own ArrayBuffer, not a copy) until this callback fires:
        // inline when the kernel takes the datagram at once, later when the socket was full. A send
        // cancelled from outside must therefore not return before the callback does, or the caller
        // reuses the payload while Node still reads it and the wire carries the new bytes. The wait
        // after a cancel is the same "free only in the completion" rule the native backends follow; it
        // is short because it ends when the socket drains or fails (closing the socket completes it).
        val completion = CompletableDeferred<Any?>()
        val callback: (Any?) -> Unit = { error -> completion.complete(error) }
        if (target != null) {
            socket.send(msg, 0, length, target.port.number, target.ip.toString(), callback)
        } else {
            // Connected wrapper only, by construction — the base type cannot reach this path.
            socket.send(msg, 0, length, callback)
        }
        val error =
            try {
                completion.await()
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { completion.await() }
                throw cancelled
            }
        if (error != null) throw DatagramSendException(nodeSendError(error, length))
    }

    override fun close() {
        if (closed) return
        closed = true
        incoming.close() // releases a parked receive() with ClosedReceiveChannelException → Closed
        runCatching { socket.removeAllListeners() }
        runCatching { socket.close { } }
        runCatching { socket.unref() }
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

    override suspend fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ) = sendPayload(payload, target = null, options)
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

    override suspend fun send(
        payload: ReadBuffer,
        to: SocketAddress,
        options: DatagramSendOptions,
    ) = sendPayload(payload, to, options)
}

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
        "EHOSTUNREACH", "ENETUNREACH", "ENETDOWN", "EHOSTDOWN", "EAFNOSUPPORT" -> DatagramSendError.Unreachable(ERRNO_NOT_SURFACED)
        "ECONNREFUSED" -> DatagramSendError.PortUnreachable
        "EACCES" -> DatagramSendError.NotPermitted(ERRNO_NOT_SURFACED)
        "EAGAIN", "ENOBUFS" -> DatagramSendError.WouldBlock
        else -> DatagramSendError.Transport(NodeSendFailure(error.toString()))
    }

/** Carrier for a `dgram.send` error that is not one of the recognized POSIX conditions. */
internal class NodeSendFailure(
    message: String,
) : RuntimeException(message)
