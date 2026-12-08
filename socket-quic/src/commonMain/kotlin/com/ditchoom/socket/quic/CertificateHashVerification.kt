package com.ditchoom.socket.quic

/**
 * How [QuicOptions.serverCertificateHashes] combines with ordinary certificate-chain validation.
 * Ignored when [QuicOptions.serverCertificateHashes] is empty.
 */
enum class CertificateHashVerification {
    /**
     * Default — browser parity (W3C WebTransport). The leaf-hash match is the **sole** trust check;
     * chain validation is skipped. This is what the browser does for `serverCertificateHashes`, and it
     * is what makes the canonical WebTransport case (a self-signed / short-lived leaf with no CA) work
     * identically on native and in the browser. Pinning the exact leaf *is* the trust decision.
     */
    HashOnly,

    /**
     * Stricter, native-only opt-in. A pinned leaf-hash match is required **and** the chain must still
     * validate (system trust, or [QuicOptions.trustedCaCertificatesPem] when set) — defense in depth for
     * a leaf that genuinely chains to a CA. NOTE: a self-signed / unchained leaf is rejected under this
     * mode even with a matching hash (the browser cannot express this mode at all).
     */
    RequireBoth,
}
