package com.ditchoom.socket.quic

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.socket.testsuite.quic.ImpairingProxy
import com.ditchoom.socket.testsuite.quic.ImpairmentPolicy
import com.ditchoom.socket.testsuite.quic.QuicImpairmentTestSuite
import com.ditchoom.socket.testsuite.quic.skipOnMissingNativeLib
import org.junit.runner.RunWith

/**
 * Android (quiche JNI) member of the shared [QuicImpairmentTestSuite] — the Android counterpart of
 * [QuicImpairmentTests] (JVM) / [LinuxQuicImpairmentTests]. Replaces the former hand-copy, which inlined
 * its own UDP-impairment proxy; both JVM and Android now drive the shared [DatagramChannelImpairingProxy]
 * (in `sharedJvmTestProtocol`, which already carries the RejectedExecutionException teardown-race guard
 * this copy first needed — 66bec0a). Inherits all six impairment tests (loss / reorder / dup /
 * latency+jitter / burst-loss-recovery / total-blackhole anti-vacuous guard).
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicImpairmentTests : QuicImpairmentTestSuite() {
    override fun testTlsConfig() = AndroidTestCerts.tlsConfig

    override fun createImpairingProxy(
        serverPort: Int,
        policy: ImpairmentPolicy,
    ): ImpairingProxy = DatagramChannelImpairingProxy(serverPort, policy)

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(AndroidQuicImpairmentTests::class, block)
}
