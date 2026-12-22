package com.ditchoom.quic.quiche

import com.ditchoom.testsuite.quic.QuicConnectCancelTestSuite
import com.ditchoom.quic.quiche.core.testing.openDescriptors as processDescriptors

/** Apple K/Native member of [QuicConnectCancelTestSuite]: the connect cancelled at every suspension point. */
class AppleQuicConnectCancelTests : QuicConnectCancelTestSuite() {
    override fun testTlsConfig() = AppleTestCerts.tlsConfig

    override fun listsDescriptors() = true

    override fun openDescriptors(): Set<Int> = processDescriptors()
}
