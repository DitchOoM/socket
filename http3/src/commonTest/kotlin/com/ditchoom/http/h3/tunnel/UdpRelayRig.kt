@file:OptIn(ExperimentalSansIoApi::class, ExperimentalDatagramApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.server.RelayListener
import com.ditchoom.http.h3.server.RelaySender
import com.ditchoom.http.h3.server.RelaySocket
import com.ditchoom.http.h3.server.UdpRelayOpener
import com.ditchoom.http.h3.varint
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramSendOptions
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

internal fun at(
    ip: String,
    port: Int,
) = SocketAddress(IpAddress(ip), Port(port))

/** Public addresses by number, which nobody here sends to. */
internal val BEN = at("8.8.4.4", 50_000)
internal val CARL = at("2600::1", 443)
internal val DORA = at("8.8.8.8", 1_024)
internal val EVE = at("8.8.8.8", 1_025)

/** What the relay of these tests tells its clients. */
internal val AT_PROXY = IpAddress("9.9.9.9") as IpAddress.V4
internal const val RELAY_PORT = 40_007

/** A relay's public socket, scripted: [arrive] is a packet of anybody's, [sent] what the proxy sent to whom. */
internal open class ScriptedDoor : AnyPeerDatagramChannel {
    private class Packet(
        val from: SocketAddress,
        val bytes: ReadBuffer,
    )

    private val inbox = Channel<Packet>(Channel.UNLIMITED)
    protected val lender = DatagramLender()
    private var ending: End = LinkFailures.weClosed
    var closed = false
        private set
    val sent = mutableListOf<Pair<SocketAddress, List<Int>>>()
    var nextSend: DatagramSend = DatagramSend.Sent
    var onSend: (SocketAddress, List<Int>) -> Unit = { _, _ -> }

    override val localAddress: SocketAddress = at("0.0.0.0", RELAY_PORT)
    override val capabilities: DatagramCapabilities = DatagramCapabilities { }
    override val delivery: DatagramDelivery = DatagramDelivery.Raw
    override val maxPayload: ByteCount = 65_507.bytes
    override val isOpen: Boolean get() = !closed

    fun arrive(
        from: SocketAddress,
        bytes: List<Int>,
    ) {
        inbox.trySend(Packet(from, wired(bytes)))
    }

    fun dies(reason: End) {
        ending = reason
        inbox.close()
    }

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        if (nextSend === DatagramSend.Sent) {
            val bytes = H3Wire.ints(payload)
            sent += to to bytes
            onSend(to, bytes)
        }
        return nextSend
    }

    override val inARow = InlineRun()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        val next = inbox.receiveCatching()
        if (!next.isSuccess) return DatagramReceipt.Closed(ending)
        val packet = next.getOrThrow()
        return lender.lend(packet.bytes, packet.from, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
    }

    override fun close() {
        closed = true
        inbox.close()
    }
}

/** A clock a test sets. Nothing waits by it. */
internal class HeldClock : Clock {
    var time = 5_000_000_000L

    override fun now(): Nanos = Nanos(time)

    override suspend fun sleepUntil(time: Nanos) = error("nothing here waits")
}

/** A public socket whose every packet is received, and its sender judged, within the call of [knock], on its thread. */
internal class SteppedDoor(
    private val lender: DatagramLender,
) : AnyPeerDatagramChannel {
    constructor() : this(DatagramLender())

    private class Packet(
        val from: SocketAddress,
        val bytes: ReadBuffer,
    )

    private var packets = emptyList<Packet>()

    /** Told each send that went out. */
    var onSend: (SocketAddress, Int) -> Unit = { _, _ -> }
    override val localAddress: SocketAddress = at("0.0.0.0", RELAY_PORT)
    override val capabilities: DatagramCapabilities = DatagramCapabilities { }
    override val delivery: DatagramDelivery = DatagramDelivery.Raw
    override val maxPayload: ByteCount = 65_507.bytes
    override val isOpen: Boolean = true

    /** [octets] of [from]'s arrive, and [socket] receives them for [to]. */
    fun knock(
        socket: RelaySocket,
        to: RelayListener,
        from: SocketAddress,
        octets: Int,
    ) = knock(socket, to, from, words(octets))

    fun knock(
        socket: RelaySocket,
        to: RelayListener,
        from: SocketAddress,
        bytes: ReadBuffer,
    ) {
        arrives(socket, to, from, bytes)
        judges(socket, to)
    }

    /** [knock], and nobody is judged yet. */
    fun arrives(
        socket: RelaySocket,
        to: RelayListener,
        from: SocketAddress,
        bytes: ReadBuffer,
    ) {
        packets = listOf(Packet(from, bytes))
        now { socket.receive(to).let { } }
    }

    fun judges(
        socket: RelaySocket,
        to: RelayListener,
    ) = now { socket.judgeWaiting(to) }

    /** Runs [what], which waits for nothing, to its end. */
    private fun now(what: suspend () -> Unit) = what.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        onSend(to, payload.remaining())
        return DatagramSend.Sent
    }

    override val inARow = InlineRun()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        val next = packets.firstOrNull() ?: return DatagramReceipt.Closed(LinkFailures.weClosed)
        packets = emptyList()
        return lender.lend(next.bytes, next.from, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
    }

    override fun close() = Unit
}

/** [octets] of nothing. */
internal fun words(octets: Int): ReadBuffer =
    BufferFactory.managed().allocate(octets.bytes).apply {
        repeat(octets) { writeByte(1) }
        resetForRead()
    }

/** Opens [doors] one after the other, and remembers where. */
internal class OpensDoors(
    vararg doors: ScriptedDoor,
) : UdpRelayOpener {
    private val doors = ArrayDeque(doors.toList())
    val asked = mutableListOf<BindTo>()

    override suspend fun open(
        scope: ConnectionScope,
        at: BindTo,
        config: TransportConfig,
    ): Outcome<AnyPeerDatagramChannel, Failure> {
        asked += at
        return Outcome.ok(doors.removeFirst())
    }
}

/** [address] as the draft writes it: IP version, address, port. */
internal fun onWire(address: SocketAddress): List<Int> {
    fun octets(
        value: Long,
        many: Int,
    ) = (many - 1 downTo 0).map { ((value shr (8 * it)) and 0xFF).toInt() }
    val port = octets(address.port.number.toLong(), 2)
    return when (val ip = address.ip) {
        is IpAddress.V4 -> listOf(4) + octets(ip.bits.toLong(), 4) + port
        is IpAddress.V6 -> listOf(6) + octets(ip.hi, 8) + octets(ip.lo, 8) + port
    }
}

internal fun assign(
    id: Long,
    address: SocketAddress,
): List<Int> = capsule(0x11, varint(id) + onWire(address))

/** The [id] in which every datagram names its peer. */
internal fun assignForAnyone(id: Long): List<Int> = capsule(0x11, varint(id) + 0)

internal fun ack(id: Long): List<Int> = capsule(0x12, varint(id))

internal fun close(id: Long): List<Int> = capsule(0x13, varint(id))

/** Remembers nothing, and lets anybody call. */
internal open class DeafListener : RelayListener {
    override fun mayCall(from: SocketAddress): Boolean = true

    override fun received(
        sender: RelaySender,
        payload: ReadBuffer,
    ) = Unit

    override fun sender(
        address: SocketAddress,
        step: UdpRelaySenderStep,
    ) = Unit

    override fun forgotten(sender: RelaySender) = Unit
}

/** A connection id of eight octets that end in [n]. */
private fun quicId(n: Int): List<Int> = List(7) { 0xA5 } + n

/** A QUIC packet with a long header (RFC 8999 section 5.1), to the id [to] from one who calls itself [from]. */
internal fun longPacket(
    to: Int,
    from: Int,
    version: Int = 1,
): List<Int> = listOf(0xC0, 0, 0, 0, version, 8) + quicId(to) + 8 + quicId(from) + List(20) { 7 }

/** A QUIC packet with a short header, to the id [to]. */
internal fun shortPacket(to: Int): List<Int> = listOf(0x40) + quicId(to) + List(20) { 7 }
