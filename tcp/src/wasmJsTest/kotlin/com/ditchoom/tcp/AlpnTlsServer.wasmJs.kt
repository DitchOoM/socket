package com.ditchoom.tcp

import com.ditchoom.tcp.testkit.contract.TlsHalfClose

internal actual suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): AlpnTlsServer = throw UnsupportedOperationException("no TCP in the browser")

internal actual val tlsHalfClose: TlsHalfClose = TlsHalfClose.OnTheWire

internal actual val tlsTruncation: TlsTruncation = TlsTruncation.LooksLikeAnEnd

internal actual val tlsServerEngine: TlsServerEngine = TlsServerEngine.OpenSsl
