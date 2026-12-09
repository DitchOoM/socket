package com.ditchoom.socket.tcp

import com.ditchoom.socket.TlsVersion

internal actual suspend fun startSessionTlsServer(
    version: TlsVersion,
    alpn: List<String>,
): SessionTlsServer = throw UnsupportedOperationException("no TCP in the browser")

internal actual fun reconnectsOver(version: TlsVersion): Reconnects = Reconnects.NotResumed
