package com.ditchoom.socket

internal actual suspend fun startAlpnTlsServer(alpn: ServerAlpn): AlpnTlsServer =
    throw UnsupportedOperationException("no TCP in the browser")

internal actual val tlsWriteShutdown: WriteShutdown = WriteShutdown.Sent
