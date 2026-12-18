package com.ditchoom.tcp

internal actual suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): AlpnTlsServer = throw UnsupportedOperationException("no TCP in the browser")

internal actual val tlsWriteShutdown: WriteShutdown = WriteShutdown.Sent

internal actual val tlsTruncation: TlsTruncation = TlsTruncation.LooksLikeAnEnd

internal actual val identitiesArePkcs12Only: Boolean = false
