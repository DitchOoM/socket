package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion

internal actual suspend fun startSessionTlsServer(
    version: TlsVersion,
    alpn: List<String>,
): SessionTlsServer = throw UnsupportedOperationException("no TCP in the browser")

internal actual fun reconnectsOver(version: TlsVersion): Reconnects = Reconnects.NotResumed

/** Node's `tls` checks the certificate against the name as given. */
internal actual fun underscoreNameCheckedBy(): UnderscoreName = UnderscoreName.CheckedAsAnyOther
