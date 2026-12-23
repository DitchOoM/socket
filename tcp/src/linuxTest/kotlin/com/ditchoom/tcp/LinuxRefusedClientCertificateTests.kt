package com.ditchoom.tcp

import kotlin.test.Test

/** The library's own TLS server requiring a client certificate, on Linux: see [assertTheFirstReadSaysTheCertificateWasRefused]. */
class LinuxRefusedClientCertificateTests {
    @Test
    fun aRefusedClientCertificateEndsTheFirstReadWithTheAlertAndNoRetryAsItIs() =
        runTestNoTimeSkipping {
            withTlsServer(LinuxRefusedClientCertificateTests::class, serverRequiringAClientCertificate()) { port ->
                trustingTheTestCertificate { assertTheFirstReadSaysTheCertificateWasRefused(port, it) }
            }
        }
}
