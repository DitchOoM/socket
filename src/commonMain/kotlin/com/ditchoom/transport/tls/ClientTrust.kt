package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Value

/** The roots a server trusts for the certificates its clients present. */
sealed interface ClientTrust {
    /** The platform's own trust store. */
    data object System : ClientTrust

    /** Only the PEM certificates in [pem] (`BEGIN CERTIFICATE`, any number), read from its position to its limit. */
    @Value
    class Anchors(
        val pem: ReadBuffer,
    ) : ClientTrust {
        override fun toString(): String = "Anchors(${pem.remaining()} bytes)"
    }
}
