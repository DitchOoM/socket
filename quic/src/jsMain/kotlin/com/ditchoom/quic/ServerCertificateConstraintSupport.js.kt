package com.ditchoom.quic

/**
 * JS has no QUIC engine at all — it has no QUIC stack (quiche has no
 * JS/wasm build; the browser has no raw UDP, and while Node's `dgram` does give `:udp` a real
 * datagram backend, no QUIC stack is wired on top of it). `connect()` therefore throws before any
 * certificate is presented and [com.ditchoom.transport.tls.CertificateCheck.ShortLivedCertificate] is never consulted.
 *
 * A browser `WebTransport` session does enforce `serverCertificateHashes` and its W3C constraints
 * natively, but that is `:webtransport`'s `WebTransportOptions.serverCertificateHashes` going
 * straight to the browser — a different surface from this module's QUIC engine, which is what this value
 * describes.
 */
@InternalQuicApi
actual val serverCertificateConstraintSupport: ServerCertificateConstraintSupport
    get() = ServerCertificateConstraintSupport.NoQuicEngine
