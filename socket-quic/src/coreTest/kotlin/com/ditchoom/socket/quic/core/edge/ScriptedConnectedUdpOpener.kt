@file:OptIn(ExperimentalDatagramApi::class, InternalQuicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ConnectedDatagramChannel
import com.ditchoom.buffer.flow.DatagramCapabilities
import com.ditchoom.buffer.flow.DatagramReadResult
import com.ditchoom.buffer.flow.DatagramSendOptions
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.LocalAddress
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.socket.quic.ConnectedUdpOpener
import com.ditchoom.socket.quic.InternalQuicApi
import com.ditchoom.socket.quic.RouteProbeFailure
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.udp.MAX_UDP_DATAGRAM_SIZE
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

    /** The `localHost` each real open asked to bind, in order — `null` is the unnamed bind. */
    val primaryBinds = mutableListOf<String?>()

    /** Probe channels handed out, so a test can assert the probe was closed. */
    val probeChannels = mutableListOf<ScriptedProbeChannel>()

    override suspend fun open(
        remoteHost: String,
        remotePort: Int,
        localHost: String?,
        localPort: Int,
        receiveBufferSize: Int,
        bufferFactory: BufferFactory,
    ): ConnectedDatagramChannel {
        if (remotePort == peerPort) {
            primaryBinds += localHost
            return ConnectedUdpOpener.Platform.open(
                remoteHost,
                remotePort,
                localHost,
                localPort,
                receiveBufferSize,
                bufferFactory,
            )
        }
        probes += remotePort
        return when (probeAnswer) {
            is ProbeAnswer.Refuse -> throw probeAnswer.cause
            is ProbeAnswer.Report ->
                ScriptedProbeChannel(SocketAddress.ofLiteral(remoteHost, remotePort), probeAnswer.localAddress)
                    .also { probeChannels += it }

            ProbeAnswer.Serve ->
                ConnectedUdpOpener.Platform.open(
                    remoteHost,
                    remotePort,
                    localHost,
                    localPort,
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
) : ConnectedDatagramChannel {
    var closed = false
        private set

    override val isOpen: Boolean get() = !closed
    override val capabilities: DatagramCapabilities = DatagramCapabilities.None
    override val maxWritableSize: Int = MAX_UDP_DATAGRAM_SIZE

    override suspend fun receive(): DatagramReadResult = DatagramReadResult.Closed()

    override suspend fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ) = fail("the route probe must never send: a connected UDP socket fixes the 4-tuple and nothing else")

    override fun close() {
        closed = true
    }
}
