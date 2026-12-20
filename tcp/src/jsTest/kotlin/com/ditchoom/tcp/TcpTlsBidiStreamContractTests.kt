@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.tcp.testkit.contract.TcpBidiStreamContract
import kotlin.test.AfterTest

/**
 * The TCP BidiStream contract with TLS over the connection: closeWrite sends close_notify and then the FIN. Not run on Apple, where
 * Network.framework puts nothing on the wire for a final send under TLS: there `closeWrite` answers `HalfCloseNotOnTheWire`
 * (asserted by `TcpTlsHalfCloseContractTests`), the one platform where the contract's half-close cannot hold.
 */
class TcpTlsBidiStreamContractTests : TcpBidiStreamContract(pairs) {
    @AfterTest
    fun disposePairs() = pairs.dispose()

    private companion object {
        val pairs = LoopbackPairs(tls = true)
    }
}
