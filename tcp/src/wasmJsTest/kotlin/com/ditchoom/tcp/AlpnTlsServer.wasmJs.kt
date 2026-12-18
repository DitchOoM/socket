package com.ditchoom.tcp

internal actual suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): AlpnTlsServer = throw UnsupportedOperationException("no TCP in the browser")

internal actual val tlsWriteShutdown: WriteShutdown = WriteShutdown.Sent

internal actual val tlsTruncation: TlsTruncation = TlsTruncation.LooksLikeAnEnd

internal actual val identitiesArePkcs12Only: Boolean = false

/** Whether closing a server ends the connections it accepted: Node destroys them with the server, every other platform keeps them. */
internal actual val serverCloseEndsAccepted: Boolean = false
