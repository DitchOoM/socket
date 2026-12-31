@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.tcp.testkit.contract.TcpByteLinkContract
import com.ditchoom.transport.InternalSocketApi

/**
 * As [TcpByteLinkContractTests], sealed on its way by the engine's own TLS, which reads what it is lent record by record. Not on Apple: the
 * contract's peer finishes and then reads on, and Network.framework ends no direction by itself under TLS ([HalfCloseNotOnTheWire]).
 */
class TlsByteLinkContractTests : TcpByteLinkContract(pairs, { ByteStreamLink(it) }) {
    private companion object {
        val pairs = LoopbackPairs(tls = true)
    }
}
