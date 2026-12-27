package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.transport.tls.ApplicationProtocol

/** Where a connection is for the waits inside the core: handshaking, established, or closed. */
internal sealed interface ConnectionPhase {
    /** The handshake is in progress. */
    data object Handshaking : ConnectionPhase

    /** The handshake completed with [applicationProtocol]; [resumption] is how it used a session ticket. */
    data class Established(
        val applicationProtocol: ApplicationProtocol,
        val resumption: QuicResumptionOutcome,
    ) : ConnectionPhase

    /** The connection closed, as [end] says. */
    data class Closed(
        val end: QuicConnectionEnd,
        val crash: CrashSite = CrashSite.None,
    ) : ConnectionPhase
}

/** Which of our threads threw where an end is [QuicConnectionEnd.Crashed]: of no use to an app, and what the trace says of it. */
internal enum class CrashSite {
    /** The end is no crash. */
    None,

    /** The connection's own work, on whichever thread ran it. */
    Processing,

    /** A caller's thread, inside the connection. */
    Caller,

    /** The loop the connection was on. */
    Loop,
}
