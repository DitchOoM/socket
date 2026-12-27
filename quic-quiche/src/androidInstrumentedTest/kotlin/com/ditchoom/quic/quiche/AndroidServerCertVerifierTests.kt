package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.ServerCertVerifierTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import org.junit.runner.RunWith
import java.io.File

/** Android member of [ServerCertVerifierTestSuite]. */
@RunWith(AndroidJUnit4::class)
class AndroidServerCertVerifierTests : ServerCertVerifierTestSuite() {
    override fun twoCertificateChainTlsConfig() =
        QuicTlsConfig.of(pemIdentity(pathOf(AndroidTestCerts.path("two-cert-chain.crt")), pathOf(AndroidTestCerts.path("cert.key"))))

    override fun twoCertificateChainPem(): String = File(AndroidTestCerts.path("two-cert-chain.crt")).readText()

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(AndroidServerCertVerifierTests::class, block)
}
