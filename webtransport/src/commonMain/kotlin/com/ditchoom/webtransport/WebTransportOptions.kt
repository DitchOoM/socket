package com.ditchoom.webtransport

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value
import com.ditchoom.transport.tls.CertificateHash

/**
 * What a client asks of one WebTransport session, on every engine. What only one engine can do is that engine's own: pooling is
 * the browser's (`BrowserWebTransport`), QUIC options, request headers and limits are HTTP/3's (`Http3WebTransport` of the `http3` module).
 *
 * @property protocols the application protocols offered to the server, in preference order (`WT-Available-Protocols`, draft section 3.3; the
 *   browser constructor's `protocols`). Empty offers none. What the server chose is [WebTransportSession.protocol].
 * @property serverCertificateHashes pinned hashes of the server's **leaf** certificate (W3C WebTransport `serverCertificateHashes`). When
 *   there are any, the session is made only if the peer's leaf hashes to one of them, and that match is the only trust check: a self-signed
 *   leaf works the same everywhere. Empty (the default) uses ordinary trust evaluation. See [CertificateHash].
 */
@ExperimentalIoApi
@Value
class WebTransportOptions private constructor(
    val protocols: List<String>,
    val serverCertificateHashes: List<CertificateHash>,
) {
    /** These options offering [names], in preference order. */
    fun withProtocols(names: List<String>): WebTransportOptions = WebTransportOptions(names, serverCertificateHashes)

    /** These options accepting a peer whose leaf certificate hashes to one of [hashes]. */
    fun withServerCertificateHashes(hashes: List<CertificateHash>): WebTransportOptions = WebTransportOptions(protocols, hashes)

    companion object {
        /** No protocol offered, ordinary trust evaluation. */
        val Default: WebTransportOptions = WebTransportOptions(emptyList(), emptyList())
    }
}
