package com.ditchoom.socket.quic

import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable

/** Nothing was opened: [refusal] says which option value cannot be honoured on this platform. */
class QuicRejected internal constructor(
    val refusal: QuicRefusal,
) : Rejected {
    override fun equals(other: Any?): Boolean = other is QuicRejected && refusal == other.refusal

    override fun hashCode(): Int = refusal.hashCode()

    override fun toString(): String = "Failure/Rejected/Quic/Rejected($refusal)"
}

/**
 * No candidate's handshake completed: [end] is how the last one attempted ended. A server certificate the check refused
 * ends as the CONNECTION_CLOSE sent for it; a name with no address, or no route to any, as
 * [QuicConnectionEnd.Network.NoUsablePath]; a connect past its timeout as [QuicConnectionEnd.TimedOut.Handshake].
 */
class QuicNotConnected internal constructor(
    val end: QuicConnectionEnd,
) : Unavailable {
    override fun equals(other: Any?): Boolean = other is QuicNotConnected && end == other.end

    override fun hashCode(): Int = end.hashCode()

    override fun toString(): String = "Failure/Unavailable/Quic/NotConnected($end)"
}

/** No listener was bound on [port]: its socket could not be opened as [fault] says (the address is in use, say). */
class QuicNotBound internal constructor(
    val port: Int,
    val fault: QuicSocketFault,
) : Unavailable {
    override fun equals(other: Any?): Boolean = other is QuicNotBound && port == other.port && fault == other.fault

    override fun hashCode(): Int = 31 * port + fault.hashCode()

    override fun toString(): String = "Failure/Unavailable/Quic/NotBound(port=$port, $fault)"
}
