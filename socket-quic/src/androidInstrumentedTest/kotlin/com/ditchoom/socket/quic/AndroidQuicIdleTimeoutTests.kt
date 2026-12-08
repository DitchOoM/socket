package com.ditchoom.socket.quic

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.socket.testsuite.quic.QuicIdleTimeoutTestSuite
import com.ditchoom.socket.testsuite.quic.skipOnMissingNativeLib
import org.junit.runner.RunWith

/**
 * Android (quiche JNI) member of the shared [QuicIdleTimeoutTestSuite] — the Android counterpart of
 * [QuicIdleTimeoutTests] (JVM) / [LinuxQuicIdleTimeoutTests]. Replaces the former hand-copy. Inherits the
 * idle-timeout typed-close and the keepalive-keeps-alive-past-idle tests (the latter wrapped in the shared
 * `withLiveQuicConnection`, a no-op on the quiche backend), with the suite's `.scaled` timeouts so a slow
 * device/emulator gets the same headroom as the other platforms.
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicIdleTimeoutTests : QuicIdleTimeoutTestSuite() {
    override fun testTlsConfig() = AndroidTestCerts.tlsConfig

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(AndroidQuicIdleTimeoutTests::class, block)
}
