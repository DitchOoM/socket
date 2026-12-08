package com.ditchoom.socket.quic.session

/**
 * A stable identifier for one connection *session*: the source connection ID this endpoint chose at
 * connect, fixed for the connection's whole life.
 *
 * This is **not** guaranteed to be on the wire — after a migration or a CID rotation it will not be —
 * so do not use it to match a packet capture. Use it for the question it answers: *which connection is
 * this?* It is the identifier that makes a reconnect cycle followable and that tells concurrent
 * connections apart in a log, which is exactly what a per-connection churn investigation needs.
 */
data class QuicSessionId(
    val hex: String,
) {
    override fun toString(): String = hex
}
