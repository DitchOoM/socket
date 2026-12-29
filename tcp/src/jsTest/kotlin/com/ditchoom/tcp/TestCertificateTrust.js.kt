package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.tls.TlsVersion

internal actual suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer = startSessionTlsServer(version)

internal actual suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit) {
    val trust = NodeTrust { arrayOf(AlpnTestCertificate.CERT_PEM) }
    block(TestClients { NodeTcpConnection(it, NetworkBinding.DefaultRoute, trust) })
}
