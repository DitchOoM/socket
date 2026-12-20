package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Value

/** What a connection's peer presented as its certificate. */
sealed interface PeerCertificates {
    /** The platform does not say. */
    data object NotReported : PeerCertificates

    /** The peer sent no certificate. */
    data object Anonymous : PeerCertificates

    /** The peer's chain as DER, leaf first, each a read-only buffer the caller owns. */
    @Value
    class Presented(
        val chain: List<ReadBuffer>,
    ) : PeerCertificates {
        override fun toString(): String = "Presented(${chain.size} certificates)"
    }
}
