package com.ditchoom.tcp.testkit.contract

import kotlin.test.AfterTest

/** The recording suite on the kit's own factory: this platform's default engine (JVM selector loop, Network.framework, Node, io_uring), through the public verbs. */
class LoopbackTcpRecordingContractTests : TcpRecordingContract(pairs) {
    @AfterTest
    fun disposePairs() = pairs.dispose()

    private companion object {
        val pairs = LoopbackTcpPairs()
    }
}
