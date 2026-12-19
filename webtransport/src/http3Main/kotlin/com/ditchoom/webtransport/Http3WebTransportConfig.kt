package com.ditchoom.webtransport

import com.ditchoom.quic.QuicOptions

/**
 * Native-only WebTransport client configuration — the full-control escape hatch for jvm/android/native
 * callers (Fork "option 3"). Where the neutral [WebTransportOptions] exposes only knobs every backing
 * (including the browser) can honor, this carries the platform-specific QUIC/TLS surface that a browser
 * build has no business seeing: custom transport parameters, peer-verification policy, pinned trust
 * anchors.
 *
 * It lives in the native (`http3Main`) source set and is reached through the native overloads of
 * [connectWebTransport] that take it, so it never appears on the common API and the browser build can't reference it —
 * exactly the honesty-by-construction the v6 capability model is built on. Common code that only needs
 * cross-platform trust uses [WebTransportOptions] (and, once landed, its neutral
 * `serverCertificateHashes`); native code that needs more reaches for this.
 *
 * @property quicOptions full QUIC transport configuration. When null, [QuicOptions.Default] is
 *   used. Either way http3 widens it for WebTransport: datagrams on, and peer-opened bidirectional streams accepted.
 */
class Http3WebTransportConfig(
    val quicOptions: QuicOptions? = null,
)
