package com.ditchoom.quic

/**
 * wasmJs has no QUIC engine at all — it has no QUIC stack (no raw UDP
 * access in WASM environments), so `connect()` throws before any certificate is presented and
 * [com.ditchoom.transport.tls.CertificateCheck.ShortLivedCertificate] is never consulted.
 *
 * A browser `WebTransport` session does enforce `serverCertificateHashes` and its W3C constraints
 * natively, but that is `:webtransport`'s `WebTransportOptions.serverCertificateHashes` going
 * straight to the browser — a different surface from this module's QUIC engine, which is what this value
 * describes.
 */
@InternalQuicApi
actual val serverCertificateConstraintSupport: ServerCertificateConstraintSupport
    get() = ServerCertificateConstraintSupport.NoQuicEngine
