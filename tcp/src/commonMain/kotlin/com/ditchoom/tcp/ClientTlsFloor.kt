package com.ditchoom.tcp

import com.ditchoom.transport.tls.MinimumTlsVersion

/**
 * The oldest TLS version any client of this library speaks (RFC 8996: nothing below 1.2), the value a server's
 * [TlsServerConfig.minimumVersion] starts at. Every platform states it to its own TLS library instead of taking that library's
 * default, which on some Android releases and older runtimes still offers TLS 1.0 and 1.1.
 */
internal val clientMinimumTlsVersion: MinimumTlsVersion = MinimumTlsVersion.Tls12

/** The minor of `1.x` for this version, as the TLS libraries' version constants count: 2 for TLS 1.2, 3 for TLS 1.3. */
internal val MinimumTlsVersion.minor: Int get() = if (this == MinimumTlsVersion.Tls13) 3 else 2
