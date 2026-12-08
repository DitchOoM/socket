package com.ditchoom.socket

import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable

/** Why a socket could not do what it was asked now, and may later. */
sealed interface SocketUnavailable : Unavailable

/** No link was made, for [why]: refused, no route, no such host, no answer in time, a handshake that failed. */
class Unreachable internal constructor(
    val why: ConnectionFailureReason,
) : SocketUnavailable {
    override fun toString(): String = "Failure/Unavailable/Socket/Unreachable($why)"
}

/** Why a socket will never do what it was asked, as asked. */
sealed interface SocketRejected : Rejected

/** The peer's certificate was not trusted, for [why]: the same dial fails the same way until the trust configuration changes. */
class Untrusted internal constructor(
    val why: ServerCertificateRejection,
) : SocketRejected {
    override fun toString(): String = "Failure/Rejected/Socket/Untrusted($why)"
}
