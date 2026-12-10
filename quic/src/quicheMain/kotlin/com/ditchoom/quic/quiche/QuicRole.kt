package com.ditchoom.quic.quiche

/**
 * Which side of the QUIC protocol a connection is.
 *
 * Decides RFC 9000 §2.1 stream-id parity and the role label in qlog and traces.
 */
internal sealed interface QuicRole {
    /** The label this role carries into a qlog filename and a trace's role field. */
    val label: String

    data object Client : QuicRole {
        override val label = "client"
    }

    data object Server : QuicRole {
        override val label = "server"
    }
}
