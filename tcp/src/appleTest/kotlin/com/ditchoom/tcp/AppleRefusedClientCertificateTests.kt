package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.transport.tls.TlsIdentity
import kotlin.io.encoding.Base64
import kotlin.test.Test

/** The library's own TLS server requiring a client certificate, on Apple: see [assertTheFirstReadSaysTheCertificateWasRefused]. */
class AppleRefusedClientCertificateTests {
    /** The certificate Apple's trust evaluation takes as a server's. */
    private val compliant =
        TlsIdentity.Pkcs12(BufferFactory.Default.wrap(Base64.decode(CompliantTestCertificatePem.P12)), "test".toCharArray())

    @Test
    fun aRefusedClientCertificateEndsTheFirstReadWithTheAlertAndNoRetryAsItIs() {
        // The system's trust service answers for the first time here, before the test's time runs: a simulator that had just booted took a minute.
        AppleSecTrustProbe.whyItCannot?.let { println("no trust service here: $it") }
        runTestNoTimeSkipping {
            withTlsServer(AppleRefusedClientCertificateTests::class, serverRequiringAClientCertificate(compliant)) { port ->
                trustingTheTestCertificate { assertTheFirstReadSaysTheCertificateWasRefused(port, it) }
            }
        }
    }
}
