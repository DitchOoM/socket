package com.ditchoom.quic.quiche

import com.ditchoom.testsuite.quic.QuicConnectCancelTestSuite
import com.ditchoom.quic.quiche.core.testing.openDescriptors as processDescriptors
import com.ditchoom.quic.quiche.core.testing.socketsAmong as processSockets

/** Apple K/Native member of [QuicConnectCancelTestSuite]: the connect cancelled at every suspension point. */
class AppleQuicConnectCancelTests : QuicConnectCancelTestSuite() {
    override fun testTlsConfig() = AppleTestCerts.tlsConfig

    override fun socketsAmong(descriptors: Set<Int>): Set<Int> = processSockets(descriptors)

    override fun listsDescriptors() = true

    override fun openDescriptors(): Set<Int> = processDescriptors()
}
