package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicServerTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import org.junit.runner.RunWith
import java.io.File

/**
 * Android (quiche JNI) run of the shared [QuicServerTestSuite] — the Android counterpart of
 * [JvmQuicServerTestSuite] / [LinuxQuicServerTests] / [AppleQuicServerTests]. Until now Android
 * hand-reimplemented a handful of the server-suite tests in [AndroidQuicLoopbackTests] (issue #72);
 * extending the shared suite instead brings Android to **full parity** (all 12 server tests) and
 * removes the divergence risk of maintaining a parallel copy.
 *
 * Subclassing works the same way it does on JVM: `testsuite`'s android variant pulls
 * `kotlin("test-junit")`, so the suite's `kotlin.test.@Test` methods carry `org.junit.@Test`, and
 * [AndroidJUnit4] discovers the inherited methods on this concrete subclass in the test APK.
 *
 * Android always uses the quiche JNI backend (like JVM/Linux), so — unlike [AppleQuicServerTests] —
 * it does **not** override [connectionCloseWithErrorIsObservedByPeer]: the JNI binding's
 * `quiche_conn_peer_error` surfaces the peer's CONNECTION_CLOSE application code, so the inherited
 * test exercises exactly the regression the old `peerConnectionCloseCodeIsObservedOverJni` guarded.
 *
 * The quiche TLS layer loads the cert chain + key from a **filesystem path**, so [AndroidTestCerts]
 * extracts the bundled PEM fixtures from the test APK to the instrumentation cache dir first.
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicServerTests : QuicServerTestSuite() {
    override fun testTlsConfig() = AndroidTestCerts.tlsConfig

    override fun localhostTlsConfig() =
        QuicTlsConfig.of(pemIdentity(pathOf(AndroidTestCerts.path("localhost.crt")), pathOf(AndroidTestCerts.path("localhost.key"))))

    override fun localhostCertPem() = File(AndroidTestCerts.path("localhost.crt")).readText()

    override fun unrelatedCaPem() = File(AndroidTestCerts.path("client-a.crt")).readText()

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(AndroidQuicServerTests::class, block)
}
