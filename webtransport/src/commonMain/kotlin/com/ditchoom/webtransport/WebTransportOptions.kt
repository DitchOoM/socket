package com.ditchoom.webtransport

import com.ditchoom.outcome.Value

/**
 * Options for opening a client WebTransport session (the connect side).
 *
 * Deliberately **neutral**: only knobs both backings can honor belong here. Native-only transport
 * tuning (QUIC transport parameters, the engine choice, extra request headers) is reached through the
 * native `Http3WebTransportConfig` overloads of [connectWebTransport], not bolted onto this common type — a browser build
 * could not honor it, and a field you cannot honor is exactly the impossible state v6 deletes.
 *
 * @property allowPooling whether this session's underlying HTTP/3 connection may be **shared** with
 *   other HTTP/3 sessions (draft-ietf-webtrans-http3; the browser `WebTransport` constructor's
 *   `allowPooling`). This is the *transparent* form of connection reuse — the platform decides — and is
 *   distinct from the explicit, app-controlled pooling of the HTTP/3 module, where you
 *   hold the connection and open sessions on it yourself. The browser honors it directly. Native does
 *   **not** transparently pool — each native [connectWebTransport] dials a dedicated connection regardless of this
 *   flag; for connection reuse on native, hold an `Http3Connection` and open many
 *   sessions on it. So on native this flag is currently a no-op (a browser-only hint).
 *   Default `false` (matches the browser default: a dedicated connection).
 * @property serverCertificateHashes pinned server **leaf**-certificate hashes (W3C WebTransport
 *   `serverCertificateHashes`). When non-empty, the session is accepted only if the peer's TLS leaf
 *   certificate hashes to one of these. Both backings use the hash match as the sole trust check by
 *   default (browser parity — a self-signed / ephemeral leaf works identically everywhere); the
 *   native-only `Http3WebTransportConfig` can opt into *also* requiring chain validation. Empty (the
 *   default) uses ordinary trust evaluation. See [WebTransportCertificateHash].
 */
@Value
class WebTransportOptions private constructor(
    val allowPooling: Boolean,
    val serverCertificateHashes: List<WebTransportCertificateHash>,
) {
    /** These options with [allowPooling] set as [allow]. */
    fun withAllowPooling(allow: Boolean): WebTransportOptions =
        WebTransportOptions.Default.withAllowPooling(allow).withServerCertificateHashes(serverCertificateHashes)

    /** These options accepting a peer whose leaf certificate hashes to one of [hashes]. */
    fun withServerCertificateHashes(hashes: List<WebTransportCertificateHash>): WebTransportOptions =
        WebTransportOptions.Default.withAllowPooling(allowPooling).withServerCertificateHashes(hashes)

    companion object {
        /** A dedicated connection, ordinary trust evaluation. */
        val Default: WebTransportOptions = WebTransportOptions.Default.withAllowPooling(false).withServerCertificateHashes(emptyList())
    }
}
