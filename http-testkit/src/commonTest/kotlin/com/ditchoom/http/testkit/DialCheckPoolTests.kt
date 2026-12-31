package com.ditchoom.http.testkit

import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.client.http
import com.ditchoom.tcp.ClientTls
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A client's pool is made with the client, from the one transport and config it was given: a connection dialled under one config's
 * [DialCheck] never serves a client with another, though both go to one origin and have one owner.
 */
class DialCheckPoolTests {
    private fun TestScope.shop(
        net: FakeNetwork,
        owner: ConnectionScope,
        config: TransportConfig,
    ) = Shop(owner.http(net.transport(ShopOrigin.dial, ClientTls.Plaintext, config = config), ShopOrigin))

    @Test
    fun anIdleConnectionOfAClientWithNoCheckIsNotUsedByOneWithACheck() =
        runTest {
            val net = cannedNetwork(mapOf("GET /orders?page=1" to Canned(body = "[]")))
            val owner = ConnectionScope(backgroundScope, net.config())
            val open = shop(net, owner, net.config())
            val checked = shop(net, owner, net.config().withDialCheck(DialCheck.PublicAddressesOnly))

            open.orders(1).fold({ }, { error("not answered: $it") })
            open.orders(1).fold({ }, { error("not answered: $it") })
            assertEquals(1, net.dials(ShopOrigin.host.toString()), "the first client keeps its connection")

            val failure = checked.orders(1).fold({ error("answered over a connection the check did not see") }, { it })
            assertIs<NotOpened.NotAllowed.DialRefused>(assertIs<RequestNotSent.NoConnection>(failure).why)
            assertEquals(1, net.dials(ShopOrigin.host.toString()))
        }
}
