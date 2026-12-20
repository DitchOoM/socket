package com.ditchoom.tcp.testkit.contract

/** The recording suite on the kit's own factory: this platform's default engine (JVM selector loop, Network.framework, Node, io_uring), through the public verbs. */
class LoopbackTcpRecordingContractTests : TcpRecordingContract(pairs) {
    private companion object {
        val pairs = LoopbackTcpPairs()
    }
}
