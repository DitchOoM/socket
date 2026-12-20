@file:OptIn(InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.tcp.testkit.contract.TcpByteLinkContract
import com.ditchoom.transport.InternalSocketApi
import kotlin.test.AfterTest

/**
 * A socket's link is held to the rules every [com.ditchoom.io.ByteLink] keeps, on every platform that has sockets: the same suite the
 * file link and the in-memory link pass, run through `:tcp-testkit`. The peer is this library's own accepted connection on loopback,
 * speaking through the same link type.
 */
class TcpByteLinkContractTests :
    TcpByteLinkContract(pairs, { ByteStreamLink(it) }) {
    @AfterTest
    fun disposePairs() = pairs.dispose()

    private companion object {
        val pairs = LoopbackPairs(tls = false)
    }
}
