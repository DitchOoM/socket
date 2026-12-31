package com.ditchoom.tcp

import kotlin.test.Test

/** The library's own TLS server requiring a client certificate, on Node: see [assertTheFirstReadSaysTheCertificateWasRefused]. */
class NodeRefusedClientCertificateTests {
    @Test
    fun aRefusedClientCertificateEndsTheFirstReadWithTheAlertAndNoRetryAsItIs() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            withTlsServer(NodeRefusedClientCertificateTests::class, serverRequiringAClientCertificate()) { port ->
                trustingTheTestCertificate { assertTheFirstReadSaysTheCertificateWasRefused(port, it) }
            }
        }
}
