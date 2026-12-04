package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.InitialCongestionWindow
import com.ditchoom.socket.quic.QuicOptions

/**
 * How a core endpoint sizes its datagrams. The core's sockets set DF, so [Probed] starts at the 1200 bytes every path
 * carries and grows toward the options' maximum as probes are acknowledged; [Configured] follows the options as given.
 *
 * A [Probed] path sends its first probe once it has sent twenty times the options' maximum, so a probe is at most a
 * twentieth of what the path sent and a short exchange sends none. Its first congestion window is
 * [PROBED_FIRST_WINDOW_DATAGRAMS] of those 1200-byte datagrams unless the options name one.
 */
internal enum class DatagramSize {
    Probed,
    Configured,
}

/**
 * Twelve datagrams of 1200 bytes, 14400 bytes: the most whole datagrams within the 14720 bytes RFC 9002 section 7.2
 * recommends for a first window, and no less than the ten datagrams of the default 1350-byte maximum.
 */
internal const val PROBED_FIRST_WINDOW_DATAGRAMS = 12L

internal fun QuicOptions.sizedBy(size: DatagramSize): QuicOptions =
    when (size) {
        DatagramSize.Probed ->
            copy(
                enablePmtuDiscovery = true,
                initialCongestionWindow =
                    when (val window = initialCongestionWindow) {
                        is InitialCongestionWindow.EngineDefault -> InitialCongestionWindow.Packets(PROBED_FIRST_WINDOW_DATAGRAMS)
                        is InitialCongestionWindow.Packets -> window
                    },
            )
        DatagramSize.Configured -> this
    }
