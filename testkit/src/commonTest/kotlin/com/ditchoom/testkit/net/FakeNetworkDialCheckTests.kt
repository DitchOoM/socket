package com.ditchoom.testkit.net

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.Port
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.transport.DialAnswer
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.DialRefusal
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** An app's [DialCheck] on the [FakeNetwork]: asked as a real connect asks it, before anything is dialled. */
class FakeNetworkDialCheckTests {
    private val public = IpAddress("8.8.8.8")
    private val metadata = IpAddress("169.254.169.254")

    private fun TestScope.serving(): FakeNetwork {
        val net = FakeNetwork(this)
        net.host("server") { launch { net.bindTcp(BindTo.anyAddress(Port(80)), ServerTls.Plaintext) { serve { } } } }
        return net
    }

    private fun resolving(vararg addresses: IpAddress) =
        TransportConfig.Default
            .withDialCheck(DialCheck.PublicAddressesOnly)
            .withNameResolution(NameResolution.Via { Resolution.Resolved(addresses.toList()) })

    private suspend fun FakeNetwork.whyNot(
        host: String,
        config: TransportConfig,
    ): NotOpened = connectTcp(Dial(host, 80), ClientTls.Plaintext, config = config) { }.fold({ error("connected") }, { it })

    @Test
    fun anAllowedAddressAfterARefusedOneIsDialledOnce() =
        runTest {
            val net = serving()
            net
                .connectTcp(
                    Dial("server", 80),
                    ClientTls.Plaintext,
                    config = resolving(metadata, public),
                ) { }
                .fold({ }, { error("not connected: $it") })
            assertEquals(1, net.dials("server"))
        }

    @Test
    fun noAddressAllowedDialsNothing() =
        runTest {
            val net = serving()
            val failure = assertIs<NotOpened.NotAllowed.DialRefused>(net.whyNot("server", resolving(metadata)))
            assertEquals(DialRefusal.NotPublic(IpKind.LinkLocal), failure.why)
            assertEquals(0, net.dials("server"))
        }

    @Test
    fun aHostWithNoResolverIsAskedAboutByItsAddressOnTheNetwork() =
        runTest {
            val net = serving()
            val asked = ArrayList<IpAddress>()
            val config =
                TransportConfig.Default.withDialCheck {
                    asked += it.address.ip
                    DialAnswer.Allow
                }
            net.connectTcp(Dial("server", 80), ClientTls.Plaintext, config = config) { }.fold({ }, { error("not connected: $it") })
            assertEquals(listOf(IpAddress(net.addressOf("server"))), asked)
            assertIs<NotOpened.NameNotFound>(net.whyNot("nowhere", config))
        }
}
