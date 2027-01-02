@file:OptIn(ExperimentalDatagramApi::class, InternalQuicApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.quiche.ConnectedUdpOpener
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.MAX_UDP_DATAGRAM_SIZE
import kotlin.test.fail

/** What [ScriptedConnectedUdpOpener] does with the route probe. The real socket is always served. */
internal sealed interface ProbeAnswer {
    /** `UdpSocket.connect` refuses the probe — no descriptors, a sandbox, no route. */
    data class Refuse(
        val cause: Throwable,
    ) : ProbeAnswer

    /** The probe connects and reports [localAddress] — including the states no real host offers. */
    data class Report(
        val localAddress: LocalAddress,
    ) : ProbeAnswer

    /** The probe is served by the platform, exactly as in production. */
    data object Serve : ProbeAnswer
}

/**
 * Serves the socket that carries traffic for real — the connection's primary path — and scripts only the route probe,
 * telling them apart by destination port: the probe never goes to [peerPort], and the real socket always does. So a
 * refusal here is a refusal of the probe alone, and the open that a wildcard fallback would reach is genuinely available.
 *
 * The seam exists because every member of [RouteProbeFailure] is a condition (no descriptors, a sandbox, a `getsockname`
 * that fails) that cannot be provoked on a real socket on demand. It stands in for the [ConnectedUdpOpener] of a
 * [UdpSocketChannelFactory].
 */
internal class ScriptedConnectedUdpOpener(
    private val peerPort: Int,
    private val probeAnswer: ProbeAnswer,
) : ConnectedUdpOpener {
    /** Destination ports the route probe was pointed at, in order. */
    val probes = mutableListOf<Int>()

    /** Where each real open asked to bind, in order. */
    val primaryBinds = mutableListOf<BindTo>()

    /** Probe channels handed out, so a test can assert the probe was closed. */
    val probeChannels = mutableListOf<ScriptedProbeChannel>()

    override suspend fun open(
        to: Dial.HostPort,
        from: BindTo,
        receiveBufferSize: Int,
        bufferFactory: BufferFactory,
    ): OnePeerDatagramChannel {
        val remotePort = to.port.number
        if (remotePort == peerPort) {
            primaryBinds += from
            return ConnectedUdpOpener.Platform.open(
                to,
                from,
                receiveBufferSize,
                bufferFactory,
            )
        }
        probes += remotePort
        return when (probeAnswer) {
            is ProbeAnswer.Refuse -> throw probeAnswer.cause
            is ProbeAnswer.Report ->
                ScriptedProbeChannel(SocketAddress(IpAddress(to.host.toString()), to.port), probeAnswer.localAddress)
                    .also { probeChannels += it }

            ProbeAnswer.Serve ->
                ConnectedUdpOpener.Platform.open(
                    to,
                    from,
                    receiveBufferSize,
                    bufferFactory,
                )
        }
    }
}

/** A connected channel that only answers [localAddress] — the one thing the route probe reads. */
internal class ScriptedProbeChannel(
    override val peer: SocketAddress,
    override val localAddress: LocalAddress,
) : OnePeerDatagramChannel {
    var closed = false
        private set

    override val isOpen: Boolean get() = !closed
    override val capabilities: DatagramCapabilities = DatagramCapabilities.None
    override val maxPayload: ByteCount = MAX_UDP_DATAGRAM_SIZE
    override val delivery: DatagramDelivery = DatagramDelivery.Raw

    override val inARow = InlineRun()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = DatagramReceipt.Closed()

    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = fail("the route probe must never send: a connected UDP socket fixes the 4-tuple and nothing else")

    override fun close() {
        closed = true
    }
}
