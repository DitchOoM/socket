package com.ditchoom.http.h3

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.testshared.pathOf
import org.junit.Assume.assumeTrue

/** JVM subclass of [Http3WebTransportLoopbackTestSuite]; it resolves certificates and skips as [JvmHttp3LoopbackTest] does. */
class JvmHttp3WebTransportLoopbackTest : Http3WebTransportLoopbackTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))

    // The one hand-written copy of :testsuite's `skipOnMissingNativeLib`. It cannot be
    // shared: :testsuite `api`s :http3, so depending on it from here is a cycle, and
    // :testkit — the shared ancestor that carries SkipReason — is published, so it must not
    // take a junit dependency to host the `assumeTrue` half. Everything except that half is shared.
    override suspend fun wrapTestBody(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: UnsatisfiedLinkError) {
            recordSkip(
                JvmHttp3WebTransportLoopbackTest::class,
                SkipReason.NativeLibraryUnavailable(e.message ?: "UnsatisfiedLinkError with no message"),
            )
            assumeTrue("Native lib not available: ${e.message}", false)
        }
    }
}
