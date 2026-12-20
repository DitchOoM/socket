package com.ditchoom.tcp.testkit.contract

import kotlin.test.AfterTest

/**
 * The kit's suites run on the factory it ships ([LoopbackTcpPairs], the default engine through the library's public verbs): what a
 * third-party engine's own factory is compared with, and the proof the suites need nothing of :tcp's internals.
 */
class LoopbackTcpPairsContractTests : TcpBidiStreamContract(pairs) {
    @AfterTest
    fun disposePairs() = pairs.dispose()

    private companion object {
        val pairs = LoopbackTcpPairs()
    }
}
