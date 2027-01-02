@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.End
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.outcome.LossKind
import com.ditchoom.tcp.testkit.contract.TcpByteLinkContract
import com.ditchoom.transport.InternalSocketApi

/**
 * As [TcpByteLinkContractTests], sealed on its way by the engine's own TLS, which reads what it is lent record by record. Not on Apple: the
 * contract's peer finishes and then reads on, and Network.framework ends no direction by itself under TLS ([HalfCloseNotOnTheWire]).
 */
class TlsByteLinkContractTests : TcpByteLinkContract(pairs, { ByteStreamLink(it) }) {
    override fun mayTellPeerResetAs(end: End): Boolean = super.mayTellPeerResetAs(end) || end.isWindowsWordForAReset()

    private companion object {
        val pairs = LoopbackPairs(tls = true)
    }
}

/**
 * Windows answers a send after the peer's reset with `WSAECONNABORTED` in some runs (seen 1 of 25 on real Windows), and the JDK passes no
 * error number on: [LossKind.DestroyedByOs] is the system's own word there.
 */
internal fun End.isWindowsWordForAReset(): Boolean = JvmHost.running == JvmHost.Windows && this is End.Lost && why == LossKind.DestroyedByOs
