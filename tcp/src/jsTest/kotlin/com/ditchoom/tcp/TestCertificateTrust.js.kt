package com.ditchoom.tcp

internal actual suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer = startSessionTlsServer(version)

internal actual suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit) {
    val trust = NodeTrust { arrayOf(AlpnTestCertificate.CERT_PEM) }
    block(TestClients { NodeClientSocket(it, trust) })
}
