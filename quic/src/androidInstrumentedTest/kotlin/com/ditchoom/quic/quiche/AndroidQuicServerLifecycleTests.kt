package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.testsuite.quic.QuicServerLifecycleTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import org.junit.runner.RunWith

/**
 * Android (quiche JNI) run of the shared [QuicServerLifecycleTestSuite] — the Android counterpart of
 * [JvmQuicServerLifecycleTestSuite] / [LinuxQuicServerLifecycleTests] / [AppleQuicServerLifecycleTests].
 *
 * Inherits every black-box lifecycle invariant (close returns promptly, blocking handlers terminate,
 * rapid bind/close cycles don't hang, the incoming-streams flow completes on connection close).
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicServerLifecycleTests : QuicServerLifecycleTestSuite() {
    override fun testTlsConfig() = AndroidTestCerts.tlsConfig

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(AndroidQuicServerLifecycleTests::class, block)
}
