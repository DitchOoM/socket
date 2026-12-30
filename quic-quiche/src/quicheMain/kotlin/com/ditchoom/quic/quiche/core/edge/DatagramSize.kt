package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.STANDARD_DATAGRAM
import com.ditchoom.quic.tuning.InitialCongestionWindow

/**
 * How a core endpoint sizes its datagrams. The core's sockets set DF, so [Probed] starts at the 1200 bytes every path
 * carries and grows toward the options' maximum as probes are acknowledged, or toward its path's interface ceiling where
 * that is larger than an Ethernet frame ([ceilingOn]); [Configured] follows the options as given.
 *
 * A [Probed] path sends its first probe once it has sent twenty times its largest probe size, so a probe is at most a
 * twentieth of what the path sent and a short exchange sends none. Its first congestion window is
 * [PROBED_FIRST_WINDOW_DATAGRAMS] of those 1200-byte datagrams unless the options name one.
 */
internal enum class DatagramSize {
    Probed,
    Configured,
}

/**
 * Twelve datagrams of 1200 bytes, 14400 bytes: the most whole datagrams within the 14720 bytes RFC 9002 section 7.2
 * recommends for a first window. Under [Configured] sizing the window is quiche's ten datagrams of the options' size,
 * 14520 bytes at the default 1452-byte maximum; a [Probed] path's window is within 1 % of it, in 1200-byte datagrams.
 */
internal const val PROBED_FIRST_WINDOW_DATAGRAMS = 12L

/** The window of [PROBED_FIRST_WINDOW_DATAGRAMS]; the refusal arm cannot be reached for a positive constant and leaves the engine's own window. */
private val PROBED_FIRST_WINDOW: InitialCongestionWindow =
    when (val made = InitialCongestionWindow.Packets.of(PROBED_FIRST_WINDOW_DATAGRAMS)) {
        is InitialCongestionWindow.Packets.Made.Ok -> made.window
        is InitialCongestionWindow.Packets.Made.NotPositive -> InitialCongestionWindow.EngineDefault
    }

internal fun QuicClientOptions.sizedBy(size: DatagramSize): QuicClientOptions =
    when (size) {
        DatagramSize.Probed -> withPmtuDiscovery(PmtuDiscovery.Probing).withInitialCongestionWindow(initialCongestionWindow.probed())
        DatagramSize.Configured -> this
    }

internal fun QuicServerOptions.sizedBy(size: DatagramSize): QuicServerOptions =
    when (size) {
        DatagramSize.Probed -> withPmtuDiscovery(PmtuDiscovery.Probing).withInitialCongestionWindow(initialCongestionWindow.probed())
        DatagramSize.Configured -> this
    }

private fun InitialCongestionWindow.probed(): InitialCongestionWindow =
    when (this) {
        is InitialCongestionWindow.EngineDefault -> PROBED_FIRST_WINDOW
        is InitialCongestionWindow.Packets -> this
    }

/**
 * What an endpoint sized by [size] advertises it receives and probes up to, on a path with [path] and buffers of
 * [datagrams]: the path's ceiling when it is probed for and is larger than both an Ethernet frame's and the options'
 * size, else the options' size.
 */
internal fun QuicOptions.ceilingOn(
    size: DatagramSize,
    path: PathCeiling,
    datagrams: DatagramClass,
): ReceiveCeiling =
    when (size) {
        DatagramSize.Configured -> ReceiveCeiling.OfOptions
        DatagramSize.Probed ->
            when (path) {
                is PathCeiling.Unknown -> ReceiveCeiling.OfOptions
                is PathCeiling.Known -> {
                    val payload = minOf(path.payload, datagrams.bytes)
                    // No larger than an Ethernet frame's: nothing above the options' size worth a probe.
                    if (payload <= STANDARD_DATAGRAM ||
                        payload <= maxUdpPayloadSize.toIntClamped()
                    ) {
                        ReceiveCeiling.OfOptions
                    } else {
                        ReceiveCeiling.OfPath(payload)
                    }
                }
            }
    }

/** The buffers an endpoint sized by [size] on a path with [path] receives into: no larger than what it advertises. */
internal fun QuicOptions.datagramsOn(
    size: DatagramSize,
    path: PathCeiling,
): DatagramClass =
    when (val ceiling = ceilingOn(size, path, DatagramClass.Jumbo)) {
        is ReceiveCeiling.OfOptions -> DatagramClass.holding(maxUdpPayloadSize.toIntClamped())
        is ReceiveCeiling.OfPath -> DatagramClass.holding(ceiling.payload)
    }
