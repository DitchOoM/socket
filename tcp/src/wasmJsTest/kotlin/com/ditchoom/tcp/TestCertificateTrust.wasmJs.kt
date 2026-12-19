package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion

internal actual suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer =
    throw UnsupportedOperationException("no TCP in the browser")

internal actual suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit): Unit =
    throw UnsupportedOperationException("no TCP in the browser")
