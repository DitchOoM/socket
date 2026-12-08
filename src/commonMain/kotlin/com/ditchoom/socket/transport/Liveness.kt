package com.ditchoom.socket.transport

/**
 * A seam a protocol implements to actively check whether an established connection is still alive,
 * faster than keepalive or the OS TCP timeout alone. A connection owner calls [probe] on a
 * network-path change, the strongest signal that a live connection may now be half-open.
 *
 * Implementations send whatever cheap round-trip their protocol already offers (MQTT `PINGREQ`,
 * WebSocket ping/pong, QUIC `PING`) and await the ack within a short deadline.
 */
fun interface Liveness {
    /**
     * Check whether the connection is currently alive.
     *
     * Called on a network-path change. Should perform a bounded round-trip and never suspend
     * indefinitely — an implementation that cannot decide within its deadline must return
     * [Result.Unknown] (treated as alive, so no connection is torn down on an inconclusive probe).
     */
    suspend fun probe(): Result

    enum class Result {
        /** The connection answered the probe — keep it. */
        Alive,

        /** The connection is confirmed dead — tear it down and reconnect immediately. */
        Dead,

        /** Liveness could not be determined — treated as [Alive]; no teardown. */
        Unknown,
    }
}
