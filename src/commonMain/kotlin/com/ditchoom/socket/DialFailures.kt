package com.ditchoom.socket

import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable

/** No link was made, for [why]: refused, no route, no such host, no answer in time, a handshake that failed. */
class Unreachable internal constructor(
    val why: ConnectionFailureReason,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/Socket/Unreachable($why)"
}

/** The peer's certificate was not trusted, for [why]: the same dial fails the same way until the trust configuration changes. */
class Untrusted internal constructor(
    val why: ServerCertificateRejection,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/Socket/Untrusted($why)"
}

/** No server was bound on [port], for [why]: the port is in use, say, or not this process's to take. */
class NotBound internal constructor(
    val port: Int,
    val why: ConnectionFailureReason,
) : Unavailable {
    override fun toString(): String = "Failure/Unavailable/Socket/NotBound(port=$port, $why)"
}

/** The server accepts none of the application protocols [offered] (RFC 7301 §3.2): the same offer fails the same way. */
class NoCommonProtocol internal constructor(
    val offered: List<ApplicationProtocol>,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/Socket/NoCommonProtocol(offered=$offered)"
}
