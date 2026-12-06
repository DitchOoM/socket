package com.ditchoom.socket

internal actual suspend fun startAlpnTlsServer(alpn: ServerAlpn): AlpnTlsServer =
    throw UnsupportedOperationException("no TCP in the browser")
