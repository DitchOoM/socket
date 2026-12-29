@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.http.Status
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.ToldFacts
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.testConfig
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** What either end of a tunnel tells the observer of its config: opened, refused and ended, and whom a client asked for only when secrets show. */
class UdpTunnelObservedTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val request = UdpTunnelRequest(PROXY, Dial("target.example", 443))

    @Test
    fun aClientTellsWhatItOpenedAndHowItEnded() =
        recordedTest {
            val told = ToldFacts()
            val (rig, client) = tunnelClient(listOf(ConnectStreamPeer().apply { send(GRANTED) }), config = told.config)
            val got =
                client
                    .openUdpTunnel(request) {
                        send(wired(listOf(1)))
                        "done"
                    }.getOrElse { fail("not opened: $it") }
            assertEquals("done", got)
            val opened = told.next<UdpTunnelOpened>()
            assertEquals(H3Role.Client, opened.role)
            val closed = told.next<UdpTunnelClosed>()
            assertIs<End.WeClosed>(closed.end, "the block's end closed it")
            assertEquals(1, closed.counts.sent)
            assertEquals(opened.at, closed.at)
            assertTrue("target.example" !in "$opened $closed", "a target is the client's own business: $opened")
            rig.end()
        }

    @Test
    fun aClientTellsWhyItGotNone() =
        recordedTest {
            val told = ToldFacts()
            val answer = H3Wire.headers(":status" to "403")
            val (rig, client) = tunnelClient(listOf(ConnectStreamPeer().apply { send(answer) }), config = told.config)
            client.openUdpTunnel(request).fold({ fail("opened") }, { })
            val why = told.next<UdpTunnelNotGranted>()
            assertEquals(Status(403), assertIs<UdpTunnelNotOpened.NotGranted.Refused>(why.why).status)
            assertTrue("target.example" !in "$why", "$why")
            rig.end()
        }

    @Test
    fun aProxyTellsWhomItRefusedAndWhy() =
        recordedTest {
            val told = ToldFacts()
            val rig = tunnelServer(UdpProxyUse.On { UdpTunnelAdmit.Refuse(Status(407)) }, OpensTarget(), config = told.config)
            rig.request(connectUdp())
            val refused = told.next<UdpTunnelRefusedByUs>()
            assertEquals(UdpTunnelRefusal.NotAdmitted, refused.why)
            assertEquals(UdpTunnelAnswer.Status(407), refused.answer)
            rig.end()
        }

    /** What a proxy says of a relay: the address it gave, who wrote to it and what became of them, and its counts. */
    @Test
    fun aProxyTellsWhoWroteToARelay() =
        recordedTest {
            val told = ToldFacts(least = AllLayers.Debug)
            val door = ScriptedDoor()
            val port = Port(RELAY_PORT)
            val relay = UdpRelayUse.On(UdpRelayAddress.V4(AT_PROXY), UdpRelayPorts(port, port)) { UdpTunnelAdmit.Allow }
            val use = UdpProxyUse.On { UdpTunnelAdmit.Allow }.withRelay(relay)
            val rig = tunnelServer(use, OpensTarget(), config = testConfig(told.config), relayOpener = OpensDoors(door))
            val client = rig.request(connectUdp("/.well-known/masque/udp/%2A/%2A/", "connect-udp-bind" to "?1"))
            runCurrent()
            client.send(dataFrame(assignForAnyone(2)))
            runCurrent()
            door.arrive(at("10.0.0.8", 50_053), listOf(1))
            door.arrive(BEN, listOf(1))
            runCurrent()
            for (to in listOf(DORA, BEN, BEN)) rig.datagrams.arrive(wired(httpDatagram(0, listOf(2) + onWire(to) + List(40) { 1 })))
            runCurrent()
            client.fin()
            runCurrent()
            // Read only now: while a test waits for a fact its virtual time runs on, and an open relay's idle hour would be over.
            val counts = told.next<UdpRelayClosed>().counts
            assertEquals(at("9.9.9.9", RELAY_PORT), told.next<UdpRelayOpened>().address)
            val senders = told.all().filterIsInstance<UdpRelaySender>().map { it.sender to it.step }
            assertEquals(listOf(at("10.0.0.8", 50_053) to UdpRelaySenderStep.Refused, BEN to UdpRelaySenderStep.LetIn), senders)
            assertEquals(listOf(1L, 1L, 1L, 1L), listOf(counts.senders, counts.sendersRefused, counts.toStrangers, counts.overAllowance))
            rig.end()
        }

    @Test
    fun aClientTellsOfItsAddress() =
        recordedTest {
            val told = ToldFacts()
            val answer =
                H3Wire.headers(":status" to "200", "connect-udp-bind" to "?1", "proxy-public-address" to "\"9.9.9.9:$RELAY_PORT\"")
            val streams = listOf(ConnectStreamPeer().apply { send(answer) }, ConnectStreamPeer().apply { send(GRANTED) })
            val (rig, client) = tunnelClient(streams, config = told.config)
            client.openUdpRelay(UdpRelayRequest(PROXY)) { assertEquals(at("9.9.9.9", RELAY_PORT), localAddress) }.getOrElse { fail("$it") }
            assertEquals(at("9.9.9.9", RELAY_PORT), told.next<UdpRelayOpened>().address)
            assertIs<End.WeClosed>(told.next<UdpTunnelClosed>().end)
            client.openUdpRelay(UdpRelayRequest(PROXY)).fold({ fail("opened") }, { })
            assertIs<UdpTunnelNotOpened.NotGranted.WithoutAddress>(told.next<UdpRelayNotGranted>().why)
            rig.end()
        }
}
