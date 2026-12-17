package com.ditchoom.http.h3

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import org.junit.Assume.assumeTrue

/** JVM subclass of [AllLayersStackedSuite]; it resolves certificates and skips as [JvmHttp3LoopbackTest] does. */
class JvmAllLayersStackedTest : AllLayersStackedSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() =
        QuicTlsConfig(
            certChainPath = certPath("cert.crt"),
            privKeyPath = certPath("cert.key"),
        )

    override suspend fun wrapTestBody(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: UnsatisfiedLinkError) {
            recordSkip(
                JvmAllLayersStackedTest::class,
                SkipReason.NativeLibraryUnavailable(e.message ?: "UnsatisfiedLinkError with no message"),
            )
            assumeTrue("Native lib not available: ${e.message}", false)
        }
    }
}
