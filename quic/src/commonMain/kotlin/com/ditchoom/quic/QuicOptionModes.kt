package com.ditchoom.quic

/** Whether a connection probes the path MTU above [QuicOptions.maxUdpPayloadSize] (RFC 9000 §14.3): [QuicOptions.pmtuDiscovery]. */
enum class PmtuDiscovery {
    /** Datagrams stay at [QuicOptions.maxUdpPayloadSize]; the default. */
    Off,

    /** Larger datagrams are probed for, and used once one is acknowledged. */
    Probing,
}

/**
 * Whether a server accepts 0-RTT, as the engine reads it: `bindQuic` sets it from the form that was called, so the listener's type and the engine
 * always agree. An application says it with [EarlyData].
 */
@InternalQuicApi
enum class EarlyDataRule {
    /** 0-RTT is refused and tickets do not permit it; the default. */
    Refused,

    /** 0-RTT is accepted, and tickets issued permit it. Early data can be replayed (RFC 8446 §8). */
    Accepted,
}

/** Whether a connection sends GREASE values (RFC 8701, RFC 9287): [QuicOptions.grease]. */
enum class Grease {
    /** Sent; the default. */
    Sent,

    /** Not sent: for a peer that wrongly refuses them. */
    Omitted,
}
