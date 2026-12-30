@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.DatagramQueueBoundOf
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.fieldsOf
import com.ditchoom.http.h3.varint
import com.ditchoom.http.h3.webtransport.taken
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** A client's address at a proxy (draft-ietf-masque-connect-udp-listen-16), against a proxy scripted octet by octet. */
class UdpRelayClientTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val request = UdpRelayRequest(PROXY)

    private fun granted(addresses: String = "\"9.9.9.9:$RELAY_PORT\", \"[2620:fe::9]:$RELAY_PORT\"") =
        H3Wire.headers(
            ":status" to "200",
            "capsule-protocol" to "?1",
            "connect-udp-bind" to "?1",
            "proxy-public-address" to addresses,
        )

    private suspend fun Http3Connection.opened(): UdpRelayChannel = openUdpRelay(request).getOrElse { fail("not opened: $it") }

    /** What the client wrote behind its request. */
    private fun ConnectStreamPeer.capsules(): List<Int> =
        wroteBytes().drop(connectUdp("/.well-known/masque/udp/%2A/%2A/", "connect-udp-bind" to "?1").size)

    private fun open(
        request: UdpRelayRequest = this.request,
        body: suspend TestScope.(UdpRelayChannel, ConnectStreamPeer, TunnelRig) -> Unit,
    ) = recordedTest {
        val peer = ConnectStreamPeer().apply { send(granted()) }
        val (rig, client) = tunnelClient(listOf(peer))
        val relay = client.openUdpRelay(request).getOrElse { fail("not opened: $it") }
        runCurrent()
        assertEquals(dataFrame(assignForAnyone(2)), peer.capsules(), "it asks for whoever writes, at once")
        body(relay, peer, rig)
        relay.close()
        runCurrent()
        assertEquals(0, client.link.datagramRoutes.size, "no route outlives its relay")
        rig.end()
    }

    private suspend fun UdpRelayChannel.next(): Pair<SocketAddress, List<Int>> {
        var got: Pair<SocketAddress, List<Int>> = BEN to listOf(-1)
        val receipt = receive { got = it.peer to taken(it.payload) }
        if (receipt is DatagramReceipt.Closed) fail("closed: ${receipt.end}")
        return got
    }

    private fun TunnelRig.came(rest: List<Int>) = datagrams.arrive(wired(httpDatagram(0, rest)))

    @Test
    fun theRequestAndTheAddressAreTheDrafts() =
        open { relay, _, _ ->
            assertEquals(at("9.9.9.9", RELAY_PORT), relay.localAddress)
            assertEquals(listOf(at("2620:fe::9", RELAY_PORT)), relay.otherAddresses)
            assertTrue(relay.isOpen)
        }

    @Test
    fun everyDatagramNamesItsSender() =
        open { relay, _, rig ->
            rig.came(listOf(2) + onWire(BEN) + listOf(1, 2))
            rig.came(listOf(2) + onWire(CARL))
            rig.came(listOf(2) + onWire(BEN) + listOf(3))
            assertEquals(BEN to listOf(1, 2), relay.next())
            assertEquals(CARL to emptyList(), relay.next())
            assertEquals(BEN to listOf(3), relay.next())
            assertEquals(DatagramSend.Sent, relay.send(CARL, wired(listOf(7))))
            assertEquals(
                listOf(0, 2) + onWire(CARL) + listOf(7),
                rig.datagrams.sent
                    .last()
                    .unsigned(),
            )
        }

    /** The reader runs inside the hand-over, as one on another thread can before the hand-over returns. */
    @Test
    fun aDatagramIsCountedBeforeItsReaderHasIt() =
        open { relay, _, rig ->
            val seen = async(UnconfinedTestDispatcher(testScheduler)) { relay.receive { relay.counts.received } }
            rig.came(listOf(2) + onWire(BEN) + listOf(1))
            runCurrent()
            assertEquals(1L, assertIs<DatagramReceipt.Received<Long>>(seen.await()).value)
            assertEquals(1L, relay.counts.received)
        }

    /** UDP has no port 0 to answer to: such a datagram is dropped, and those behind it arrive. */
    @Test
    fun aSenderWithoutAPortIsNobody() =
        open { relay, _, rig ->
            rig.came(listOf(2) + onWire(BEN).dropLast(2) + listOf(0, 0, 1))
            rig.came(listOf(2) + onWire(BEN) + listOf(2))
            assertEquals(BEN to listOf(2), relay.next())
        }

    /** The first answer to somebody offers a context for it, and the address goes out until the proxy agreed. */
    @Test
    fun whoIsAnsweredGetsAContextOfItsOwn() =
        open { relay, peer, rig ->
            assertEquals(DatagramSend.Sent, relay.send(BEN, wired(listOf(1))))
            runCurrent()
            assertEquals(dataFrame(assignForAnyone(2)), peer.capsules(), "nobody wrote: there is nothing to save")
            rig.came(listOf(2) + onWire(BEN) + listOf(1))
            relay.next()
            relay.send(BEN, wired(listOf(2))).let { }
            runCurrent()
            assertEquals(dataFrame(assignForAnyone(2)) + dataFrame(assign(4, BEN)), peer.capsules())
            assertEquals(
                listOf(0, 2) + onWire(BEN) + listOf(2),
                rig.datagrams.sent
                    .last()
                    .unsigned(),
            )
            peer.send(dataFrame(ack(2) + ack(4)))
            runCurrent()
            relay.send(BEN, wired(listOf(3))).let { }
            assertEquals(
                listOf(0, 4, 3),
                rig.datagrams.sent
                    .last()
                    .unsigned(),
            )
            rig.came(listOf(4, 9))
            assertEquals(BEN to listOf(9), relay.next())
            // The proxy forgets it: the long way again.
            peer.send(dataFrame(close(4)))
            runCurrent()
            relay.send(BEN, wired(listOf(5))).let { }
            assertEquals(
                listOf(0, 2) + onWire(BEN) + listOf(5),
                rig.datagrams.sent
                    .last()
                    .unsigned(),
            )
        }

    @Test
    fun aRefusedContextIsNotAskedForAgain() =
        open { relay, peer, rig ->
            rig.came(listOf(2) + onWire(BEN) + listOf(1))
            relay.next()
            relay.send(BEN, wired(listOf(2))).let { }
            peer.send(dataFrame(close(4)))
            runCurrent()
            repeat(3) { relay.send(BEN, wired(listOf(2))).let { } }
            runCurrent()
            assertEquals(dataFrame(assignForAnyone(2)) + dataFrame(assign(4, BEN)), peer.capsules())
        }

    @Test
    fun theProxysContextIsTaken() =
        open { relay, peer, rig ->
            peer.send(dataFrame(assign(1, CARL)))
            runCurrent()
            assertEquals(dataFrame(assignForAnyone(2)) + dataFrame(ack(1)), peer.capsules())
            rig.came(listOf(1, 6))
            assertEquals(CARL to listOf(6), relay.next())
            relay.send(CARL, wired(listOf(7))).let { }
            assertEquals(
                listOf(0, 1, 7),
                rig.datagrams.sent
                    .last()
                    .unsigned(),
            )
        }

    /** More senders than are remembered: each is named still, and none is lost. */
    @Test
    fun aThousandSendersAreNamed() =
        open(request.withQueue(assertIs<DatagramQueueBoundOf.Made>(DatagramQueueBound.of(1_024)).bound)) { relay, _, rig ->
            val all = List(1_000) { at("8.8.8.8", 1_000 + it) }
            for ((i, one) in all.withIndex()) rig.came(listOf(2) + onWire(one) + listOf(i and 0xFF))
            for ((i, one) in all.withIndex()) assertEquals(one to listOf(i and 0xFF), relay.next())
        }

    @Test
    fun withoutAnAddressThereIsNoRelay() {
        val answers =
            listOf(
                GRANTED,
                H3Wire.headers(":status" to "200", "connect-udp-bind" to "?1"),
                H3Wire.headers(":status" to "200", "proxy-public-address" to "\"9.9.9.9:1\""),
                granted("nonsense"),
            )
        for (answer in answers) {
            recordedTest {
                val peer = ConnectStreamPeer().apply { send(answer) }
                val (rig, client) = tunnelClient(listOf(peer))
                val why = client.openUdpRelay(request).fold({ fail("opened: $it") }, { it })
                assertIs<UdpTunnelNotOpened.NotGranted.WithoutAddress>(why)
                runCurrent()
                assertTrue(peer.did.any { it is EndpointDid.Reset }, "${peer.did}")
                rig.end()
            }
        }
    }

    @Test
    fun theProxysNoIsItsStatus() =
        recordedTest {
            val peer = ConnectStreamPeer().apply { send(H3Wire.headers(":status" to "403")).also { fin() } }
            val (rig, client) = tunnelClient(listOf(peer))
            val why = client.openUdpRelay(request).fold({ fail("opened: $it") }, { it })
            assertIs<UdpTunnelNotOpened>(why)
            rig.end()
        }

    /** The app cannot unsay what the request is. */
    @Test
    fun theAppsFieldsDoNotReplaceTheRequests() =
        recordedTest {
            val peer = ConnectStreamPeer().apply { send(granted()) }
            val (rig, client) = tunnelClient(listOf(peer))
            val fields = fieldsOf("Connect-UDP-Bind" to "?0", "authorization" to "Bearer x")
            val relay = client.openUdpRelay(request.withFields(fields)).getOrElse { fail("not opened: $it") }
            runCurrent()
            val head = connectUdp("/.well-known/masque/udp/%2A/%2A/", "connect-udp-bind" to "?1", "authorization" to "Bearer x")
            assertEquals(head, peer.wroteBytes().take(head.size))
            relay.close()
            rig.end()
        }

    @Test
    fun aProxyThatBreaksARuleEndsTheRelay() {
        for (wrong in listOf(assignForAnyone(1), assign(2, BEN), ack(4), ack(1), assign(0, BEN))) {
            open { relay, peer, _ ->
                peer.send(dataFrame(wrong))
                runCurrent()
                assertTrue(EndpointDid.Reset(Http3ErrorCode.MESSAGE_ERROR) in peer.did, "$wrong: ${peer.did}")
                assertTrue(!relay.isOpen)
            }
        }
        open { _, peer, rig ->
            rig.came(varint(0) + 1)
            runCurrent()
            assertTrue(EndpointDid.Reset(Http3ErrorCode.DATAGRAM_ERROR) in peer.did, "${peer.did}")
        }
    }

    /** A proxy that lets nobody new in any more gives no relay. */
    @Test
    fun withoutAnyoneItIsOver() =
        open { relay, peer, _ ->
            val end = async { relay.awaitEnd() }
            peer.send(dataFrame(close(2)))
            runCurrent()
            assertEquals<End>(End.PeerFinished, end.await())
        }

    @Test
    fun theProxysFinEndsEveryWait() =
        open { relay, peer, _ ->
            val reading = async { relay.receiveEach { } }
            peer.fin()
            runCurrent()
            assertEquals<End>(End.PeerFinished, relay.awaitEnd())
            assertTrue(reading.isCompleted)
            assertEquals(DatagramSend.Dropped.Closed, relay.send(BEN, wired(listOf(1))))
        }
}
