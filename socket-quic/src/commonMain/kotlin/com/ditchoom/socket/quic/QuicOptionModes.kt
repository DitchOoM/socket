package com.ditchoom.socket.quic

/** Whether a connection verifies its peer's certificate chain: [QuicOptions.peerVerification]. */
enum class PeerVerification {
    /** The chain must verify against the trust anchors; the default. */
    Required,

    /**
     * Not verified: for tests and pinned peers. A [pinned hash][QuicOptions.serverCertificateHashes], a
     * [verifier][QuicOptions.serverCertVerifiers] or [trusted anchors][QuicOptions.trustedCaCertificatesPem] still check.
     */
    Skipped,
}

/** Whether a connection probes the path MTU above [QuicOptions.maxUdpPayloadSize] (RFC 9000 §14.3): [QuicOptions.pmtuDiscovery]. */
enum class PmtuDiscovery {
    /** Datagrams stay at [QuicOptions.maxUdpPayloadSize]; the default. */
    Off,

    /** Larger datagrams are probed for, and used once one is acknowledged. */
    Probing,
}

/** Whether a server accepts 0-RTT from resuming clients (RFC 9001 §4.6.1): [QuicOptions.earlyData]. */
enum class ServerEarlyData {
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
