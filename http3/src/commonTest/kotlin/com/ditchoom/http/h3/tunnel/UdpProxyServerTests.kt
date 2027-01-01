@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.NoDatagrams
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.server.Http3Told
import com.ditchoom.http.h3.server.UdpTargetOpener
import com.ditchoom.http.h3.toQpack
import com.ditchoom.http.h3.webtransport.getRequest
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A UDP proxy (RFC 9298 section 3.1) against a client scripted octet by octet and a target that is no socket. */
class UdpProxyServerTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val anyone = UdpProxyUse.On { UdpTunnelAdmit.Allow }
    private val granted = arrayOf(":status" to "200", "capsule-protocol" to "?1")

    private fun status(
        code: Int,
        error: String,
    ) = arrayOf(":status" to "$code", "proxy-status" to "udp-proxy; error=$error")

    /** An open tunnel on stream 0 of a proxy, and what its target saw. */
    private fun open(
        use: UdpProxyUse.On = anyone,
        body: suspend TestScope.(ConnectStreamPeer, TunnelRig, ScriptedTarget) -> Unit,
    ) = recordedTest {
        val opener = OpensTarget()
        val rig = tunnelServer(use, opener)
        val client = rig.request(connectUdp())
        runCurrent()
        assertTrue(client.answered(*granted), "${client.did}")
        assertEquals(listOf(Dial("192.0.2.6", 443)), opener.asked)
        body(client, rig, opener.target)
        client.fin()
        runCurrent()
        rig.end()
    }

    @Test
    fun packetsGoBothWays() =
        open { _, rig, target ->
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 1, 2))))
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0))))
            runCurrent()
            assertEquals(listOf(listOf(1, 2), emptyList()), target.sent)
            target.arrive(listOf(7))
            target.arrive(emptyList())
            runCurrent()
            assertEquals(listOf(listOf(0, 0, 7), listOf(0, 0)), rig.datagrams.sent.map { it.unsigned() })
        }

    @Test
    fun aCapsuleOfAClientReachesTheTargetToo() =
        open { client, _, target ->
            client.send(dataFrame(capsule(0x7777, listOf(1)) + capsule(0, listOf(0, 3))))
            client.send(dataFrame(capsule(0, listOf(2, 3))))
            runCurrent()
            assertEquals(listOf(listOf(3)), target.sent)
        }

    /** RFC 9298 section 5: the proxy may take datagrams before it knows the target: here they wait for no one and are dropped. */
    @Test
    fun aDatagramBeforeTheTunnelIsOpenIsDropped() =
        recordedTest {
            val gate = CompletableDeferred<Unit>()
            val opener = OpensTarget()
            val rig =
                tunnelServer(
                    UdpProxyUse.On {
                        gate.await()
                        UdpTunnelAdmit.Allow
                    },
                    opener,
                )
            val client = rig.request(connectUdp())
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 1))))
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertTrue(client.answered(*granted))
            assertEquals(emptyList(), opener.target.sent)
            client.fin()
            rig.end()
        }

    @Test
    fun theTargetsPacketsAreNeverFragmentedAndTheirSizeIsAnsweredWithADrop() =
        open { _, rig, target ->
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 1))))
            runCurrent()
            assertEquals(com.ditchoom.io.datagram.Fragmentation.Forbidden, target.options.single().fragmentation)
            target.nextSend = DatagramSend.Dropped.TooBig
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 1))))
            // And what comes from the target too large for the connection is dropped, not cut.
            target.arrive(List(1_300) { 1 })
            target.arrive(listOf(5))
            runCurrent()
            assertEquals(listOf(listOf(0, 0, 5)), rig.datagrams.sent.map { it.unsigned() })
            target.nextSend = DatagramSend.Sent
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 9))))
            runCurrent()
            assertEquals(listOf(9), target.sent.last(), "the tunnel goes on")
        }

    @Test
    fun theClientsEndEndsTheStream() {
        for (ends in listOf<(ConnectStreamPeer) -> Unit>({ it.fin() }, { it.resetWith(Http3ErrorCode.REQUEST_CANCELLED) })) {
            open { client, _, _ ->
                ends(client)
                runCurrent()
                assertTrue(client.did.any { it is EndpointDid.Finished || it is EndpointDid.Reset }, "${client.did}")
            }
        }
    }

    @Test
    fun aTargetThatIsGoneResetsTheStreamWithConnectError() {
        for (goes in listOf<(TunnelRig, ScriptedTarget) -> Unit>(
            { _, target -> target.dies(LinkFailures.networkGone) },
            { rig, target ->
                target.nextSend = DatagramSend.Dropped.Unreachable
                rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 1))))
            },
        )) {
            open { client, rig, target ->
                goes(rig, target)
                runCurrent()
                assertTrue(EndpointDid.Reset(Http3ErrorCode.CONNECT_ERROR) in client.did, "${client.did}")
            }
        }
    }

    @Test
    fun aMalformedDatagramResetsTheStreamAlone() =
        open { client, rig, _ ->
            rig.datagrams.arrive(wired(httpDatagram(0, emptyList())))
            runCurrent()
            assertTrue(EndpointDid.Reset(Http3ErrorCode.DATAGRAM_ERROR) in client.did, "${client.did}")
            val other = rig.request(getRequest(), id = 4).apply { fin() }
            runCurrent()
            assertTrue(other.wroteBytes().isNotEmpty(), "the connection goes on")
        }

    @Test
    fun anIdleTunnelEndsAndAnyDatagramKeepsIt() =
        open { client, rig, target ->
            advanceTimeBy(119.seconds)
            target.arrive(listOf(1))
            advanceTimeBy(119.seconds)
            rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, 1))))
            advanceTimeBy(119.seconds)
            assertTrue(EndpointDid.Finished !in client.did, "a datagram came every 119 s")
            advanceTimeBy(2.seconds)
            assertTrue(EndpointDid.Finished in client.did, "two minutes with none: ${client.did}")
        }

    @Test
    fun aTunnelWithNoIdleLimitStays() =
        open(anyone.withLimits(UdpTunnelLimits.Default.withIdle(kotlin.time.Duration.INFINITE))) { client, _, _ ->
            advanceTimeBy(600.minutes)
            assertTrue(EndpointDid.Finished !in client.did)
        }

    @Test
    fun whatIsOverTheRateIsDroppedEitherWay() =
        open(
            anyone.withLimits(UdpTunnelLimits.Default.withConnection(UdpTunnelShare(16, UdpTunnelRate.PerSecond.of(20, 1_000_000.bytes)))),
        ) { _, rig, target ->
            repeat(10) { rig.datagrams.arrive(wired(httpDatagram(0, listOf(0, it)))) }
            runCurrent()
            assertEquals(2, target.sent.size, "a tenth of a second's 20 a second at once")
            target.arrive(listOf(1))
            runCurrent()
            assertEquals(0, rig.datagrams.sent.size, "both ways share it")
            advanceTimeBy(1.seconds)
            target.arrive(listOf(1))
            runCurrent()
            assertEquals(1, rig.datagrams.sent.size)
        }

    /** The answer of a proxy as [use] says, over [opener], to the request [bytes]. */
    private fun refused(
        bytes: List<Int>,
        vararg answer: Pair<String, String>,
        use: UdpProxyUse = anyone,
        opener: UdpTargetOpener = OpensTarget(),
    ) = recordedTest {
        val rig = tunnelServer(use, opener)
        val client = rig.request(bytes)
        runCurrent()
        assertTrue(client.answered(*answer), "wanted ${answer.toList()}: ${client.did}")
        rig.end()
    }

    @Test
    fun theDefaultServerIsNoProxy() {
        assertEquals(UdpProxyUse.Off, Http3Told().http3.udpProxy)
        refused(connectUdp(), ":status" to "501", use = UdpProxyUse.Off)
    }

    @Test
    fun aPathThatIsNotTheProxysIs404AndABadTargetIs400() {
        refused(connectUdp("/elsewhere"), ":status" to "404")
        refused(connectUdp("/.well-known/masque/udp/192.0.2.6/0/"), ":status" to "400")
        refused(connectUdp("/.well-known/masque/udp/fe80%3A%3A1%25eth0/53/"), ":status" to "400")
    }

    @Test
    fun theAdmissionsNoIsItsStatus() {
        refused(connectUdp(), ":status" to "407", use = UdpProxyUse.On { UdpTunnelAdmit.Refuse(Status(407)) })
        refused(connectUdp(), ":status" to "403", use = UdpProxyUse.On { UdpTunnelAdmit.Refuse(Status(200)) })
        refused(connectUdp(), ":status" to "500", use = UdpProxyUse.On { error("broken") })
    }

    @Test
    fun theAdmissionSeesWhoAsksForWhat() =
        recordedTest {
            val asks = mutableListOf<UdpTunnelAsk>()
            val rig =
                tunnelServer(
                    UdpProxyUse.On {
                        asks += it
                        UdpTunnelAdmit.Refuse(Status(403))
                    },
                    OpensTarget(),
                )
            rig.request(connectUdp("/.well-known/masque/udp/example.org/53/", "authorization" to "Bearer x"))
            runCurrent()
            val ask = asks.single()
            assertEquals(Dial("example.org", 53), ask.target)
            assertEquals(Authority("proxy.test"), ask.authority)
            assertEquals(rig.datagrams.peer, ask.client)
            assertTrue(QpackHeaderField("authorization", "Bearer x") in ask.fields.toQpack(), "${ask.fields.toQpack()}")
            rig.end()
        }

    private fun fails(failure: Failure) = UdpTargetOpener { _, _, _ -> Outcome.failed(failure) }

    @Test
    fun aSocketThatCannotBeMadeIsSaidWithoutDetails() {
        val target = Dialed.Target(Dial("192.0.2.6", 443))
        for (noWay in listOf(TransportFailure.Connect.HostUnreachable(target), TransportFailure.Connect.NetworkUnreachable(target))) {
            refused(connectUdp(), *status(502, "destination_ip_unroutable"), opener = fails(NotOpened(noWay, target)))
        }
        val ours =
            listOf(
                TransportFailure.Connect.NoLocalPort(target),
                TransportFailure.Connect.AccessDenied(target, NetworkAccess.SystemPolicy),
                TransportFailure.Resource.NoSocket(),
            )
        for (why in ours) refused(connectUdp(), *status(503, "proxy_internal_error"), opener = fails(NotOpened(why, target)))
    }

    /** The proxy's own public address is this machine: a packet to it leaves from it. */
    @Test
    fun aTargetThatIsTheProxyItselfIsRefusedUnlessTheAppChecksItself() {
        val self = SocketAddress(IpAddress("192.0.2.6"), Port(443))

        fun own() = OpensTarget(ScriptedTarget(self, LocalAddress.of(SocketAddress(self.ip, Port(5000)))))
        refused(connectUdp(), *status(403, "destination_ip_prohibited"), opener = own())
        refused(connectUdp(), *granted, use = anyone.withTargets(UdpTunnelTargets.Checked(DialCheck.None)), opener = own())
    }

    /** Whether the target is this machine cannot be told, so it is taken to be. */
    @Test
    fun aSocketThatDoesNotSayWhereItIsIsNotUsed() =
        refused(
            connectUdp(),
            *status(403, "destination_ip_prohibited"),
            opener = OpensTarget(ScriptedTarget(localAddress = LocalAddress.Unknown)),
        )

    /** How many of [times] tunnels asked for on [rig] are granted; each stays open, or with [closing] ends before the next is asked for. */
    private fun TestScope.grantedOf(
        rig: TunnelRig,
        times: Int,
        closing: Boolean = false,
        from: Long = 0,
    ): Int =
        (0 until times).count {
            val client = rig.request(connectUdp(), from + it * 4L)
            runCurrent()
            val yes = client.answered(*granted)
            if (closing) client.fin()
            runCurrent()
            yes
        }

    /** A limit for each connection alone is none for a client that opens more of them. */
    @Test
    fun aClientWithManyConnectionsHasOneLimitAndAnotherClientItsOwn() =
        recordedTest {
            val rigs = List(6) { tunnelServer(anyone, OpensTarget(), at("203.0.113.7", 1_000 + it)) }
            assertEquals(64, rigs.sumOf { grantedOf(it, 16) }, "six connections of sixteen")
            val other = tunnelServer(anyone, OpensTarget(), at("203.0.113.8", 1_000))
            assertEquals(16, grantedOf(other, 16))
            (rigs + other).forEach { it.end() }
        }

    /** Whom the app turns away takes no place of those it lets in. */
    @Test
    fun aClientThatIsNotAdmittedTakesNobodysPlace() =
        recordedTest {
            val use = UdpProxyUse.On { if (it.client.port.number == 1) UdpTunnelAdmit.Refuse(Status(403)) else UdpTunnelAdmit.Allow }
            val stranger = tunnelServer(use, OpensTarget(), at("203.0.113.7", 1))
            assertEquals(0, grantedOf(stranger, 600, closing = true))
            val guest = tunnelServer(use, OpensTarget(), at("203.0.113.7", 2))
            assertEquals(16, grantedOf(guest, 16))
            listOf(stranger, guest).forEach { it.end() }
        }

    /** A subscriber has a /64: its other addresses are the same client. */
    @Test
    fun aClientsManyIpv6AddressesAreOneClient() =
        recordedTest {
            val rigs = List(6) { tunnelServer(anyone, OpensTarget(), at("2001:db8:1:2::$it", 1_000)) }
            assertEquals(64, rigs.sumOf { grantedOf(it, 16) })
            rigs.forEach { it.end() }
        }

    /** Tunnels opened and closed one after the other ask one port after the other: what is open at once does not bound that. */
    @Test
    fun aClientThatOpensAndClosesTunnelsIsBoundedByTheSecond() =
        recordedTest {
            val rig = tunnelServer(anyone, OpensTarget(), at("203.0.113.7", 1_000))
            assertEquals(64, grantedOf(rig, 200, closing = true))
            advanceTimeBy(1_001.milliseconds)
            assertEquals(64, grantedOf(rig, 200, closing = true, from = 800))
            rig.end()
        }

    private fun at(
        ip: String,
        port: Int,
    ) = FakeDatagrams(peer = SocketAddress(IpAddress(ip), Port(port)))

    @Test
    fun aRequestWithContentIsMalformed() =
        recordedTest {
            for (field in listOf("content-length", "content-type")) {
                val rig = tunnelServer(anyone, OpensTarget())
                val client = rig.request(connectUdp(more = arrayOf(field to "0")))
                runCurrent()
                assertEquals(EndpointDid.Reset(Http3ErrorCode.MESSAGE_ERROR), client.did.first { it is EndpointDid.Reset }, field)
                rig.end()
            }
        }

    @Test
    fun aClientWithoutDatagramsIs501() =
        recordedTest {
            val connect = Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L)
            for (rig in listOf(
                tunnelServer(anyone, OpensTarget(), settings = listOf(connect)),
                tunnelServer(anyone, OpensTarget(), datagrams = NoDatagrams),
            )) {
                val client = rig.request(connectUdp())
                runCurrent()
                assertTrue(client.answered(":status" to "501"), "${client.did}")
                rig.end()
            }
        }

    @Test
    fun aClientThatNeverSaysItsSettingsIsRejected() =
        recordedTest {
            val rig = tunnelServer(anyone, OpensTarget(), settings = emptyList())
            val client = rig.request(connectUdp())
            advanceTimeBy(14.seconds)
            assertEquals(emptyList(), client.did)
            advanceTimeBy(2.seconds)
            assertTrue(EndpointDid.Reset(Http3ErrorCode.REQUEST_REJECTED) in client.did, "${client.did}")
            rig.end()
        }

    @Test
    fun oneTunnelTooManyIs503AndALeftPlaceIsFree() =
        recordedTest {
            val opener = OpensTarget()
            val rig =
                tunnelServer(anyone.withLimits(UdpTunnelLimits.Default.withConnection(UdpTunnelShare(1, UdpTunnelRate.Unlimited))), opener)
            val first = rig.request(connectUdp(), 0)
            runCurrent()
            val second = rig.request(connectUdp(), 4)
            runCurrent()
            assertTrue(second.answered(*status(503, "connection_limit_reached")), "${second.did}")
            first.fin()
            runCurrent()
            val third = rig.request(connectUdp(), 8)
            runCurrent()
            assertTrue(third.answered(*granted), "${third.did}")
            third.fin()
            rig.end()
        }

    @Test
    fun aLimitOfNothingIsNoLimit() {
        assertFailsWith<UdpTunnelLimitOutOfRange> { UdpTunnelShare(0, UdpTunnelRate.Unlimited) }
        assertFailsWith<UdpTunnelLimitOutOfRange> { UdpTunnelLimits.Default.withIdle(0.seconds) }
        assertFailsWith<UdpTunnelLimitOutOfRange> { UdpTunnelRate.PerSecond.of(0, 1.bytes) }
        assertFailsWith<UdpTunnelLimitOutOfRange> { UdpTunnelRate.PerSecond.of(1, 0.bytes) }
    }

    @Test
    fun anotherProtocolOverConnectIsStill501() =
        refused(
            H3Wire.headers(":method" to "CONNECT", ":protocol" to "connect-ip", ":scheme" to "https", ":authority" to "p", ":path" to "/"),
            ":status" to "501",
        )
}
