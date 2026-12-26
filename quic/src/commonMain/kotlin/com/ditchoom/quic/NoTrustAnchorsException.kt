package com.ditchoom.quic

/**
 * A client that verifies its peer, with no CAs pinned, found no CA certificate in the host's trust store: none of [searched]
 * exists, can be read and holds one. No server could be verified, so none is dialled. Pin CAs in [QuicOptions.trustedCaCertificatesPem] or install the host's CA certificates.
 */
class NoTrustAnchorsException(
    val searched: List<String>,
) : IllegalStateException("no system CA certificates to verify the peer against; looked at $searched")
