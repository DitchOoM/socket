package com.ditchoom.quic

import com.ditchoom.outcome.Value
import kotlin.time.Duration

/** The first hop's kind, which sets the handshake's RTT prior: 40, 80, 150, 700 and 333 ms in declaration order. */
enum class LinkClass { Ethernet, Wifi, Cellular, Satellite, Unknown }

/** How long a handshake may take before the connection ends. */
sealed interface HandshakePolicy {
    /** The connection ends with a handshake timeout once [bound] has passed since the connect without confirmation. */
    @Value
    class Bounded(
        val bound: Duration,
    ) : HandshakePolicy

    /** Only the idle timeout ends a handshake. */
    data object UntilClosed : HandshakePolicy
}
