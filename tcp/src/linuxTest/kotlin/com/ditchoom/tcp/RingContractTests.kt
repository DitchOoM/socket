@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.tcp.testkit.contract.TcpBidiStreamContract
import com.ditchoom.tcp.testkit.contract.TcpByteLinkContract
import com.ditchoom.transport.InternalSocketApi

private fun ringPairs(tls: Boolean) =
    LoopbackPairs(tls, listener = { LinuxEngine.Ring.listener(it) }, dialler = { LinuxEngine.Ring.client(it) })

/** The TCP BidiStream contract over io_uring. [TcpBidiStreamContractTests] runs it over epoll, the engine an app gets. */
class RingBidiStreamContractTests : TcpBidiStreamContract(pairs) {
    private companion object {
        val pairs = ringPairs(tls = false)
    }
}

/** The TCP BidiStream contract with TLS over io_uring. */
class RingTlsBidiStreamContractTests : TcpBidiStreamContract(pairs) {
    private companion object {
        val pairs = ringPairs(tls = true)
    }
}

/** A machine's link over io_uring. */
class RingByteLinkContractTests : TcpByteLinkContract(pairs, { ByteStreamLink(it) }) {
    private companion object {
        val pairs = ringPairs(tls = false)
    }
}

/** A machine's link over io_uring, sealed on its way. */
class RingTlsByteLinkContractTests : TcpByteLinkContract(pairs, { ByteStreamLink(it) }) {
    private companion object {
        val pairs = ringPairs(tls = true)
    }
}
