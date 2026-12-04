package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicResumptionOutcome

/** Where a connection is for the waits inside the core: handshaking, established, or closed. */
internal sealed interface ConnectionPhase {
    /** The handshake is in progress. */
    data object Handshaking : ConnectionPhase

    /** The handshake completed with [negotiatedAlpn]; [resumption] is how it used a session ticket. */
    data class Established(
        val negotiatedAlpn: String,
        val resumption: QuicResumptionOutcome,
    ) : ConnectionPhase

    /** The connection closed, as [end] says. */
    data class Closed(
        val end: QuicConnectionEnd,
    ) : ConnectionPhase
}
