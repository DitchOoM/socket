@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.Zone
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Status
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.DatagramQueueBoundOf
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.NoDatagrams
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.webtransport.taken
import com.ditchoom.http.h3.webtransport.underSession
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.receive
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A client's UDP tunnel (RFC 9298 section 3) against a proxy scripted octet by octet. */
class UdpTunnelClientTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val request = UdpTunnelRequest(PROXY, Dial("192.0.2.6", 443))

    private suspend fun Http3Connection.opened(request: UdpTunnelRequest = this@UdpTunnelClientTests.request): UdpTunnel =
        openUdpTunnel(request).getOrElse { fail("not opened: $it") }

    private suspend fun Http3Connection.refused(request: UdpTunnelRequest = this@UdpTunnelClientTests.request): UdpTunnelNotOpened =
        assertIs(openUdpTunnel(request).fold({ fail("opened: $it") }, { it }))

    /** The body run on an open tunnel, its stream's peer [ConnectStreamPeer] and its connection's datagrams. */
    private fun open(body: suspend TestScope.(UdpTunnel, ConnectStreamPeer, TunnelRig) -> Unit) =
        recordedTest {
            val peer = ConnectStreamPeer().apply { send(GRANTED) }
            val (rig, client) = tunnelClient(listOf(peer))
            val tunnel = client.opened()
            body(tunnel, peer, rig)
            tunnel.close()
            runCurrent()
            assertEquals(0, client.link.datagramRoutes.size, "no route outlives its tunnel")
            rig.end()
        }

    @Test
    fun theRequestIsTheRfcs() =
        recordedTest {
            val peer = ConnectStreamPeer().apply { send(GRANTED) }
            val (rig, client) = tunnelClient(listOf(peer))
            val tunnel = client.opened()
            assertEquals(connectUdp().size, peer.wroteBytes().size, "the head of section 3.4 and nothing else")
            assertTrue(tunnel.isOpen)
            assertEquals(LocalAddress.Unknown, tunnel.localAddress)
            tunnel.close()
            rig.end()
        }

    @Test
    fun aPayloadGoesOutBehindItsStreamAndContextAndComesBackTheSameWay() =
        open { tunnel, _, rig ->
            assertEquals(DatagramSend.Sent, tunnel.send(wired(listOf(1, 2, 3))))
            assertEquals(DatagramSend.Sent, tunnel.send(wired(listOf(9)).apply { position(1) }))
            assertEquals(listOf(listOf(0, 0, 1, 2, 3), listOf(0, 0)), rig.datagrams.sent.map { it.unsigned() })

            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 4, 5))))
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0))))
            assertEquals(listOf(4, 5), received(tunnel))
            assertEquals(emptyList(), received(tunnel), "an empty UDP payload is one")
        }

    private suspend fun received(tunnel: UdpTunnel): List<Int> {
        var got = emptyList<Int>()
        val receipt = tunnel.receive { got = taken(it.payload) }
        if (receipt is DatagramReceipt.Closed) fail("closed: ${receipt.end}")
        return got
    }

    @Test
    fun aDatagramCapsuleCarriesAPayloadCutAtEveryOctet() {
        val wire =
            dataFrame(
                capsule(0x3F, listOf(1, 2)) + capsule(0, listOf(0, 6, 7)) + capsule(0x12345, List(3_000) { 1 }) + capsule(0, listOf(0, 8)),
            )
        // The long capsule nobody knows is cut at its ends and once inside.
        val cuts = (0..30) + listOf(1_000) + (wire.size - 10..wire.size)
        for (cut in cuts) {
            recordedTest {
                val peer = ConnectStreamPeer().apply { send(GRANTED) }
                val (rig, client) = tunnelClient(listOf(peer))
                val tunnel = client.opened()
                if (cut > 0) peer.send(wire.take(cut))
                runCurrent()
                if (cut < wire.size) peer.send(wire.drop(cut))
                assertEquals(listOf(6, 7), received(tunnel), "cut at $cut")
                assertEquals(listOf(8), received(tunnel), "cut at $cut")
                assertTrue(tunnel.isOpen, "an unknown capsule ends nothing")
                tunnel.close()
                rig.end()
            }
        }
    }

    @Test
    fun aCapsuleTooLongToHoldIsSkippedAndCounted() =
        open { tunnel, peer, _ ->
            peer.send(dataFrame(capsule(0, listOf(0) + List(2_048) { 1 })))
            peer.send(dataFrame(capsule(0, listOf(0) + List(2_047) { 2 })))
            assertEquals(2_047, received(tunnel).size)
            assertEquals(1, tunnel.counts.receivesDropped)
        }

    /** The reader runs inside the hand-over, as one on another thread can before the hand-over returns. */
    @Test
    fun aDatagramIsCountedBeforeItsReaderHasIt() =
        open { tunnel, _, rig ->
            val seen = async(UnconfinedTestDispatcher(testScheduler)) { tunnel.receive { tunnel.counts.received } }
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 5))))
            runCurrent()
            assertEquals(1L, assertIs<DatagramReceipt.Received<Long>>(seen.await()).value)
            assertEquals(1L, tunnel.counts.received)
        }

    @Test
    fun aDatagramOfAContextNobodyRegisteredIsDroppedAndCounted() =
        open { tunnel, peer, rig ->
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(2, 1, 1))))
            peer.send(dataFrame(capsule(0, listOf(4, 1))))
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 5))))
            assertEquals(listOf(5), received(tunnel))
            runCurrent()
            assertEquals(2, tunnel.counts.unknownContext)
            assertTrue(tunnel.isOpen)
        }

    @Test
    fun aDatagramWithoutAContextIsMalformedInEitherForm() =
        listOf<suspend (ConnectStreamPeer, TunnelRig) -> Unit>(
            { _, rig -> rig.datagrams.arrive(wired(httpDatagram(0, emptyList()))) },
            { _, rig -> rig.datagrams.arrive(wired(httpDatagram(0, listOf(0x40)))) },
            { peer, _ -> peer.send(dataFrame(capsule(0, emptyList()))) },
            { peer, _ -> peer.send(dataFrame(capsule(0, listOf(0xC0, 1)))) },
        ).forEachIndexed { row, send ->
            open { tunnel, peer, rig ->
                send(peer, rig)
                assertEquals<End>(Http3Violation.UdpTunnelH3.UdpTunnelContextIdCut, tunnel.awaitEnd(), "row $row")
                runCurrent()
                assertTrue(EndpointDid.Reset(Http3ErrorCode.DATAGRAM_ERROR) in peer.did, "row $row: ${peer.did}")
                assertEquals(DatagramSend.Dropped.Closed, tunnel.send(wired(listOf(1))))
                assertIs<DatagramReceipt.Closed>(tunnel.receive { })
            }
        }

    @Test
    fun aStreamThatEndsSaysHow() {
        val rows =
            listOf<Pair<(ConnectStreamPeer) -> Unit, String>>(
                { p: ConnectStreamPeer -> p.fin() } to End.PeerFinished.toString(),
                { p: ConnectStreamPeer -> p.resetWith(Http3ErrorCode.CONNECT_ERROR) } to
                    End.PeerReset(QuicAppErrorCode(Http3ErrorCode.CONNECT_ERROR)).toString(),
                { p: ConnectStreamPeer ->
                    p.send(dataFrame(listOf(0, 5, 0, 1)))
                    p.fin()
                } to Http3Violation.UdpTunnelH3.UdpTunnelCapsuleTruncated(4.bytes).toString(),
                { p: ConnectStreamPeer -> p.connectionGone(ENDED) } to ENDED.underSession().toString(),
            )
        for ((does, end) in rows) {
            open { tunnel, peer, _ ->
                does(peer)
                assertEquals(end, tunnel.awaitEnd().toString())
                assertEquals(end, assertIs<DatagramReceipt.Closed>(tunnel.receive { }).end.toString())
            }
        }
    }

    @Test
    fun aFrameThatIsNoDataOnTheStreamEndsTheConnection() =
        recordedTest {
            val peer = ConnectStreamPeer().apply { send(GRANTED) }
            val (rig, client) = tunnelClient(listOf(peer))
            val tunnel = client.opened()
            peer.send(GRANTED)
            assertIs<Http3Violation.Placement.UnexpectedFrame>(tunnel.awaitEnd())
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, rig.quic.closeErrorCode.await())
            rig.end()
        }

    @Test
    fun closingFinishesTheStreamAndTheTunnel() =
        open { tunnel, peer, _ ->
            tunnel.close()
            assertIs<End.WeClosed>(tunnel.awaitEnd())
            runCurrent()
            assertTrue(EndpointDid.Finished in peer.did, "${peer.did}")
            assertTrue(EndpointDid.Stopped(Http3ErrorCode.NO_ERROR) in peer.did, "${peer.did}")
        }

    @Test
    fun aPayloadOverTheRoomIsTooBigAndNeverCut() =
        open { tunnel, _, rig ->
            assertEquals(1_198.bytes, tunnel.maxPayload, "a Quarter Stream ID and a Context ID, one octet each")
            assertEquals(DatagramSend.Dropped.TooBig, tunnel.send(wired(List(1_199) { 1 })))
            assertEquals(DatagramSend.Sent, tunnel.send(wired(List(1_198) { 1 })))
            assertEquals(1, tunnel.counts.sendsTooBig)
            assertEquals(
                1_200,
                rig.datagrams.sent
                    .single()
                    .size,
            )
        }

    @Test
    fun aFullConnectionDropsAndCounts() =
        open { tunnel, _, rig ->
            rig.datagrams.nextSend = DatagramSend.Dropped.Full
            assertEquals(DatagramSend.Dropped.Full, tunnel.send(wired(listOf(1))))
            assertEquals(1, tunnel.counts.sendsDropped)
            assertEquals(0, tunnel.counts.sent)
        }

    @Test
    fun waitingForRoomAsksForItUntilItIsThere() =
        open { tunnel, _, rig ->
            val before = rig.datagrams.askedForRoom
            assertTrue(before >= 1, "an opened tunnel asks at once")
            val room = async { tunnel.awaitRoomFor(1_200.bytes) }
            advanceTimeBy(200.milliseconds)
            assertTrue(!room.isCompleted)
            assertTrue(rig.datagrams.askedForRoom > before)
            rig.datagrams.maxPayload = 1_202.bytes
            assertEquals(UdpTunnelRoom.Enough, room.await())
            val never = async { tunnel.awaitRoomFor(1_201.bytes) }
            advanceTimeBy(100.milliseconds)
            tunnel.close()
            assertIs<End.WeClosed>(assertIs<UdpTunnelRoom.Ended>(never.await()).end)
        }

    /** A reader that is slow loses the oldest and holds up nothing: the connection's next request stream works. */
    @Test
    fun nobodyReadingLosesTheOldestAndHoldsUpNothing() =
        recordedTest {
            val peers = List(2) { ConnectStreamPeer().apply { send(GRANTED) } }
            val (rig, client) = tunnelClient(peers)
            val two = (DatagramQueueBound.of(2) as DatagramQueueBoundOf.Made).bound
            val slow = client.opened(request.withQueue(two))
            val other = client.opened()
            repeat(5) { rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, it)))) }
            rig.datagrams.arrive(wired(httpDatagram(4, listOf(0, 42))))
            assertEquals(listOf(42), received(other), "the other tunnel is not held up")
            assertEquals(listOf(3), received(slow))
            assertEquals(listOf(4), received(slow))
            assertEquals(3, slow.counts.receivesDropped)
            slow.close()
            other.close()
            rig.end()
        }

    @Test
    fun aProxyThatSaysNoSaysWhy() =
        recordedTest {
            val rows =
                listOf(
                    H3Wire.headers(":status" to "403", "proxy-status" to "p; error=destination_ip_prohibited") to 403,
                    H3Wire.headers(":status" to "501") to 501,
                )
            for ((answer, status) in rows) {
                val peer = ConnectStreamPeer().apply { send(answer) }
                val (rig, client) = tunnelClient(listOf(peer))
                assertEquals(Status(status), assertIs<UdpTunnelNotOpened.NotGranted.Refused>(client.refused()).status)
                assertEquals(0, client.link.datagramRoutes.size)
                rig.end()
            }
        }

    @Test
    fun aTwoHundredThatHasContentIsNoTunnel() =
        recordedTest {
            val rows =
                listOf(
                    H3Wire.headers(":status" to "200", "content-length" to "0") to ContentField.ContentLength,
                    H3Wire.headers(":status" to "200", "content-type" to "text/html") to ContentField.ContentType,
                    H3Wire.headers(":status" to "204") to ContentField.None,
                    H3Wire.headers(":status" to "206") to ContentField.None,
                )
            for ((answer, field) in rows) {
                val peer = ConnectStreamPeer().apply { send(answer) }
                val (rig, client) = tunnelClient(listOf(peer))
                assertEquals(field, assertIs<UdpTunnelNotOpened.NotGranted.WithContent>(client.refused()).field)
                runCurrent()
                assertTrue(peer.did.any { it is EndpointDid.Reset || it is EndpointDid.Stopped }, "${peer.did}")
                rig.end()
            }
        }

    @Test
    fun aProxyThatResetsOrSaysNothing() =
        recordedTest {
            val reset = ConnectStreamPeer().apply { resetWith(Http3ErrorCode.REQUEST_REJECTED) }
            val (rig, client) = tunnelClient(listOf(reset, StalledStream(emptyList())))
            assertEquals(UdpTunnelNotOpened.NotGranted.Reset(Http3ErrorCode.REQUEST_REJECTED), client.refused())
            val silent = async { client.refused() }
            advanceTimeBy(14.seconds)
            assertTrue(!silent.isCompleted)
            advanceTimeBy(2.seconds)
            assertEquals(UdpTunnelNotOpened.NotGranted.AnswerTooLate, silent.await())
            rig.end()
        }

    @Test
    fun nothingIsSentToAProxyThatCannot() =
        recordedTest {
            suspend fun why(
                datagrams: FakeDatagrams,
                settings: List<Http3Setting>,
                target: Host = Host("192.0.2.6"),
            ): UdpTunnelNotOpened {
                val peer = ConnectStreamPeer()
                val (rig, client) = tunnelClient(listOf(peer), datagrams, settings)
                val why = client.refused(UdpTunnelRequest(PROXY, Dial(target, Port(443))))
                assertEquals(emptyList(), peer.did)
                rig.end()
                return why
            }
            val both = TUNNEL_SETTINGS.toList()
            val zoned = Host.Literal(IpAddress.V6(0xfe80L shl 48, 1L, Zone.Index(InterfaceIndex(3L))))
            assertEquals(UdpTunnelNotOpened.NotAsked.NoQuicDatagrams, why(NoDatagrams, both))
            assertEquals(UdpTunnelNotOpened.NotAsked.ProxyLacksSupport, why(FakeDatagrams(), both.take(1)))
            assertEquals(UdpTunnelNotOpened.NotAsked.ProxyLacksSupport, why(FakeDatagrams(), both.drop(1)))
            assertEquals(
                UdpTunnelNotOpened.NotAsked.ProxyLacksSupport,
                why(FakeDatagrams(), listOf(Http3Setting(Http3SettingId.H3_DATAGRAM, 0L), both[0])),
            )
            assertEquals(UdpTunnelNotOpened.NotAsked.ZoneInTarget, why(FakeDatagrams(), both, zoned))
        }
}
