package com.ditchoom.tcp

import com.ditchoom.tcp.testkit.contract.TlsHalfClose

internal actual suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): AlpnTlsServer = throw UnsupportedOperationException("no TCP in the browser")

internal actual val tlsHalfClose: TlsHalfClose = TlsHalfClose.OnTheWire

internal actual fun rawNegotiatedProtocol(socket: TcpConnection): String = "not read on this platform"

internal actual val tlsTruncation: TlsTruncation = TlsTruncation.LooksLikeAnEnd

internal actual val identitiesArePkcs12Only: Boolean = false
