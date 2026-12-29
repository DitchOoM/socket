@file:OptIn(ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Status
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.capsule
import com.ditchoom.http.h3.dataFrame
import com.ditchoom.http.h3.server.UdpRelayOpener
import com.ditchoom.http.h3.varint
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.TransportFailure
import com.ditchoom.udp.UdpBindError
import com.ditchoom.udp.UdpNotBound
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A proxy that gives an address of its own (draft-ietf-masque-connect-udp-listen-16), against a client scripted octet by octet. */
class UdpRelayServerTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val onePort = UdpRelayPorts(Port(RELAY_PORT), Port(RELAY_PORT))
    private val giving = UdpRelayUse.On(UdpRelayAddress.V4(AT_PROXY), onePort) { UdpTunnelAdmit.Allow }

    /** A proxy whose tunnels nobody may open: what admits a relay is asked alone. */
    private fun proxy(relay: UdpRelayUse) = UdpProxyUse.On { UdpTunnelAdmit.Refuse(Status(403)) }.withRelay(relay)

    private fun askForAny(
        path: String = "/.well-known/masque/udp/%2A/%2A/",
        vararg more: Pair<String, String> = arrayOf("connect-udp-bind" to "?1"),
    ) = connectUdp(path, *more)

    private val granted =
        arrayOf(
            ":status" to "200",
            "capsule-protocol" to "?1",
            "connect-udp-bind" to "?1",
            "proxy-public-address" to "\"9.9.9.9:$RELAY_PORT\"",
        )

    /** What a client sees and does on stream 0 of a proxy that granted it an address. */
    private inner class Client(
        val stream: ConnectStreamPeer,
        val rig: TunnelRig,
        val door: ScriptedDoor,
        private val test: TestScope,
    ) {
        private val head = stream.wroteBytes().size

        /** The capsules the proxy wrote. */
        fun capsules(): List<Int> = stream.wroteBytes().drop(head)

        /** The payloads that came, each behind its context. */
        fun came(): List<List<Int>> = rig.datagrams.sent.map { it.unsigned().drop(1) }

        fun says(vararg capsules: List<Int>) {
            stream.send(dataFrame(capsules.toList().flatten()))
            test.runCurrent()
        }

        /** A datagram for [to] in the context [context] that names its peer. */
        fun sends(
            to: SocketAddress,
            payload: List<Int>,
            context: Long = 2,
        ) = sendsRaw(varint(context) + onWire(to) + payload)

        fun sendsRaw(rest: List<Int>) {
            rig.datagrams.arrive(wired(httpDatagram(0, rest)))
            test.runCurrent()
        }

        fun knock(
            from: SocketAddress,
            payload: List<Int> = List(100) { 1 },
        ) {
            door.arrive(from, payload)
            test.runCurrent()
        }

        fun wasReset(code: Long) = EndpointDid.Reset(code) in stream.did
    }

    private fun open(
        relay: UdpRelayUse.On = giving,
        use: (UdpProxyUse.On) -> UdpProxyUse.On = { it },
        body: suspend TestScope.(Client) -> Unit,
    ) = recordedTest {
        val door = ScriptedDoor()
        val rig = tunnelServer(use(proxy(relay)), OpensTarget(), relayOpener = OpensDoors(door))
        val stream = rig.request(askForAny())
        runCurrent()
        assertTrue(stream.answered(*granted), "${stream.did}")
        body(Client(stream, rig, door, this))
        stream.fin()
        runCurrent()
        rig.end()
    }

    /** [open], and the client asked for whoever writes. */
    private fun listening(
        relay: UdpRelayUse.On = giving,
        use: (UdpProxyUse.On) -> UdpProxyUse.On = { it },
        body: suspend TestScope.(Client) -> Unit,
    ) = open(relay, use) { client ->
        client.says(assignForAnyone(2))
        assertEquals(dataFrame(ack(2)), client.capsules())
        body(client)
    }

    @Test
    fun whoeverWritesReachesTheClientByNameAndIsAnswered() =
        // Unchecked: before it judges an IPv6 address, an Apple or Android host asks the real network whether that is translated.
        listening(use = { it.withTargets(UdpTunnelTargets.Checked(DialCheck.None)) }) { client ->
            client.knock(BEN, listOf(1, 2))
            client.knock(CARL, emptyList())
            assertEquals(listOf(listOf(2) + onWire(BEN) + listOf(1, 2), listOf(2) + onWire(CARL)), client.came())
            client.sends(BEN, listOf(3))
            client.sends(CARL, emptyList())
            assertEquals(listOf(BEN to listOf(3), CARL to emptyList()), client.door.sent)
        }

    /** The one dangerous place: whatever a client says, nothing goes to somebody who did not write to this door first. */
    @Test
    fun nothingGoesToSomebodyWhoDidNotWriteFirst() =
        listening { client ->
            client.sends(BEN, listOf(1))
            client.says(assign(4, BEN))
            assertEquals(dataFrame(ack(2)) + dataFrame(close(4)), client.capsules(), "nor may it have a context")
            client.sendsRaw(listOf(4, 1))
            client.knock(BEN)
            val otherPort = SocketAddress(BEN.ip, Port(BEN.port.number + 1))
            client.sends(otherPort, listOf(1))
            client.sends(DORA, listOf(1))
            assertEquals(emptyList(), client.door.sent)
            client.sends(BEN, listOf(1))
            assertEquals(1, client.door.sent.size)
        }

    @Test
    fun nothingPassesBeforeTheClientAskedForAnyone() =
        open { client ->
            client.knock(BEN)
            assertEquals(emptyList(), client.came())
            client.says(assignForAnyone(2))
            client.sends(BEN, listOf(1))
            assertEquals(emptyList(), client.door.sent, "one that was turned away did not write")
        }

    /** Private and special addresses are nobody a relay has to do with, although they wrote first. */
    @Test
    fun aPrivateAddressIsRefusedThoughItWroteFirst() =
        listening(giving.withLimits(UdpRelayLimits.Default.withNewSendersPerSecond(10_000))) { client ->
            val inside =
                listOf(
                    "127.0.0.1",
                    "10.0.0.8",
                    "192.168.1.1",
                    "169.254.169.254",
                    "100.64.0.1",
                    "0.0.0.0",
                    "224.0.0.1",
                    "::1",
                    "fd00::1",
                    "fe80::1",
                )
            // And the relay's own address, or two relays of one proxy could be led in a circle.
            for (ip in inside + "9.9.9.9" + "::ffff:10.0.0.8" + "::ffff:9.9.9.9") {
                client.knock(at(ip, 50_053))
                client.sends(at(ip, 50_053), listOf(1))
            }
            assertEquals(emptyList(), client.came())
            assertEquals(emptyList(), client.door.sent)
            client.knock(BEN)
            assertEquals(1, client.came().size, "and none of them was only one too many")
        }

    @Test
    fun anAppThatAllowsPrivateAddressesHasThem() =
        listening(use = { it.withTargets(UdpTunnelTargets.Checked(DialCheck.None)) }) { client ->
            client.knock(at("10.0.0.8", 50_053), listOf(1))
            client.sends(at("10.0.0.8", 50_053), listOf(2))
            assertEquals(listOf(at("10.0.0.8", 50_053) to listOf(2)), client.door.sent)
        }

    /** RFC 9000's rule for an address nobody has proven: three times what came from it, headers counted. */
    @Test
    fun beforeItAnswersASenderGetsThreeTimesWhatItWrote() =
        listening { client ->
            client.knock(BEN, List(72) { 1 })
            client.sends(BEN, List(273) { 1 })
            assertEquals(0, client.door.sent.size, "300 octets with the headers, and 301 are too many")
            client.sends(BEN, List(172) { 1 })
            client.sends(BEN, List(72) { 1 })
            client.sends(BEN, emptyList())
            assertEquals(listOf(172, 72), client.door.sent.map { it.second.size })
            client.knock(BEN, listOf(1))
            repeat(20) { client.sends(BEN, List(1_000) { 1 }) }
            assertEquals(22, client.door.sent.size, "it answered")
        }

    /** Even one that answered gets no more than [the room][com.ditchoom.http.h3.server.RelaySocket] until it writes again. */
    @Test
    fun aSenderThatFellSilentGetsAMebibyteAndNoMore() =
        listening(
            giving.withLimits(UdpRelayLimits.Default.withRate(UdpTunnelRate.Unlimited)),
            use = { it.withLimits(UNLIMITED) },
        ) { client ->
            client.knock(BEN)
            client.sends(BEN, listOf(1))
            client.knock(BEN)
            repeat(1_000) { client.sends(BEN, List(1_172) { 1 }) }
            assertEquals(1 + 1_048_576 / 1_200, client.door.sent.size)
            client.knock(BEN)
            client.sends(BEN, listOf(1))
            assertEquals(2 + 1_048_576 / 1_200, client.door.sent.size)
        }

    @Test
    fun aSilentSenderIsForgottenHoweverMuchIsSentToIt() =
        listening { client ->
            client.knock(BEN)
            client.sends(BEN, listOf(1))
            client.knock(BEN)
            repeat(119) {
                advanceTimeBy(1.seconds)
                client.sends(BEN, listOf(1))
            }
            assertEquals(120, client.door.sent.size)
            advanceTimeBy(1.seconds)
            client.sends(BEN, listOf(1))
            assertEquals(120, client.door.sent.size)
            client.knock(BEN)
            client.sends(BEN, listOf(1))
            assertEquals(121, client.door.sent.size, "it may knock again")
        }

    /** A full memory: whoever did not write again goes first, and then the one that is silent longest. */
    @Test
    fun aFullMemoryKeepsWhoWroteAgainLonger() =
        listening(giving.withLimits(UdpRelayLimits.Default.withSenders(2))) { client ->
            client.knock(BEN)
            client.sends(BEN, listOf(1))
            client.knock(BEN)
            client.knock(EVE)
            client.knock(DORA)
            client.sends(EVE, listOf(1))
            client.sends(DORA, listOf(1))
            client.sends(BEN, listOf(2))
            assertEquals(listOf(BEN, DORA, BEN), client.door.sent.map { it.first })
            client.knock(DORA)
            client.knock(EVE)
            client.sends(EVE, listOf(1))
            client.sends(DORA, listOf(3))
            client.sends(BEN, listOf(3))
            assertEquals(
                listOf(EVE, DORA),
                client.door.sent
                    .drop(3)
                    .map { it.first },
                "BEN is silent longest",
            )
        }

    /** What the services on these ports pour on an address somebody forged costs a client nothing, and no new sender its turn. */
    @Test
    fun aServiceThatReflectsIsNoCaller() =
        listening(giving.withLimits(UdpRelayLimits.Default.withNewSendersPerSecond(1))) { client ->
            for (port in listOf(53, 123, 1_900, 5_353, 11_211)) client.knock(at("8.8.4.4", port))
            assertEquals(emptyList(), client.came())
            client.knock(BEN)
            assertEquals(1, client.came().size)
        }

    /** 6to4 and NAT64 write an IPv4 address in an IPv6 one: the relay's own is refused so too. */
    @Test
    fun theRelaysOwnAddressIsRefusedInEveryForm() =
        listening(giving.withLimits(UdpRelayLimits.Default.withNewSendersPerSecond(10_000))) { client ->
            for (ip in listOf("9.9.9.9", "::ffff:9.9.9.9", "64:ff9b::909:909", "2002:909:909::1")) client.knock(at(ip, 50_000))
            assertEquals(emptyList(), client.came())
        }

    /** Those who wrote to a port that was given back still write to it: the next client gets another one while there is one. */
    @Test
    fun aPortRestsBeforeItIsGivenAgain() =
        recordedTest {
            val range = UdpRelayPorts(Port(40_000), Port(40_002))
            val doors = OpensDoors(*Array(28) { ScriptedDoor() })
            val rig =
                tunnelServer(
                    proxy(UdpRelayUse.On(UdpRelayAddress.V4(AT_PROXY), range) { UdpTunnelAdmit.Allow }),
                    OpensTarget(),
                    relayOpener = doors,
                )
            var id = 0L

            suspend fun once() {
                val stream = rig.request(askForAny(), id = id)
                id += 4
                runCurrent()
                stream.fin()
                runCurrent()
            }
            // Ports are drawn at random: three draws of three are all different by luck once in five times, and eight times in a row never.
            repeat(8) { round ->
                repeat(3) { once() }
                assertEquals(
                    3,
                    doors.asked
                        .takeLast(3)
                        .toSet()
                        .size,
                    "each another one in round $round: ${doors.asked}",
                )
                advanceTimeBy(121.seconds)
            }
            repeat(3) { once() }
            assertEquals(27, doors.asked.size)
            once()
            assertEquals(28, doors.asked.size, "none is left that rested, and a client gets one all the same")
            rig.end()
        }

    @Test
    fun newSendersAreLetInAtABoundedPace() =
        listening(giving.withLimits(UdpRelayLimits.Default.withNewSendersPerSecond(20))) { client ->
            repeat(50) { client.knock(at("8.8.8.8", 1_000 + it)) }
            assertEquals(2, client.came().size, "a tenth of a second's 20")
            advanceTimeBy(1.seconds)
            client.knock(at("8.8.8.8", 2_000))
            assertEquals(3, client.came().size)
        }

    /** A relay's own rate holds either way by itself, and the proxy's is none of what others send. */
    @Test
    fun aFloodFillsTheRelaysOwnRateAndNotTheProxys() {
        fun rate(datagrams: Int) = UdpTunnelRate.PerSecond.of(datagrams, Int.MAX_VALUE.bytes)
        val limits = UNLIMITED.withProxy(UdpTunnelShare(16, rate(50)))
        listening(giving.withLimits(UdpRelayLimits.Default.withRate(rate(100))), use = { it.withLimits(limits) }) { client ->
            client.knock(BEN)
            client.sends(BEN, listOf(1))
            advanceTimeBy(1.seconds)
            repeat(50) { client.knock(BEN) }
            assertEquals(1 + 10, client.came().size, "a tenth of a second's 100, and not of the proxy's 50")
            repeat(50) { client.sends(BEN, listOf(1)) }
            assertEquals(1 + 5, client.door.sent.size, "what the client sends has the proxy's rate as every tunnel's has")
        }
    }

    /** The config names a network that is not here. It is asked once: another port would find no other network. */
    @Test
    fun aProxyWithoutAnAllowedNetworkGivesNoAddress(): TestResult {
        var asked = 0
        val refusing =
            UdpRelayOpener { _, at, config ->
                asked++
                Outcome.failed(NotBound(at, TransportFailure.Listen.NoAllowedNetwork(config.networks, NetworkRefusal.NoneIsHere)))
            }
        val answer = arrayOf(":status" to "503", "proxy-status" to "udp-proxy; error=proxy_internal_error")
        return refused(askForAny(), *answer, opener = refusing) { assertEquals(1, asked) }
    }

    /** The proxy offers one that answered a context of its own, and uses it once the client agreed. */
    @Test
    fun oneThatAnsweredGetsAContextOfItsOwn() =
        listening { client ->
            client.knock(BEN, listOf(1))
            client.sends(BEN, listOf(1))
            client.knock(BEN, listOf(2))
            assertEquals(dataFrame(ack(2)) + dataFrame(assign(1, BEN)), client.capsules())
            assertEquals(listOf(2) + onWire(BEN) + listOf(2), client.came().last(), "a datagram may overtake the offer")
            client.says(ack(1))
            client.knock(BEN, listOf(3))
            assertEquals(listOf(1, 3), client.came().last())
            client.sendsRaw(listOf(1, 4))
            assertEquals(BEN to listOf(4), client.door.sent.last())
            advanceTimeBy(121.seconds)
            runCurrent()
            assertEquals(dataFrame(ack(2)) + dataFrame(assign(1, BEN)) + dataFrame(close(1)), client.capsules(), "forgotten, and said so")
            client.sendsRaw(listOf(1, 4))
            assertEquals(2, client.door.sent.size)
        }

    @Test
    fun aClientsOwnContextWorksAndStaysWhenItTakesNobodyNew() =
        listening { client ->
            client.knock(BEN, listOf(1))
            client.says(assign(4, BEN), close(2))
            assertEquals(dataFrame(ack(2)) + dataFrame(ack(4)), client.capsules())
            client.knock(BEN, listOf(5))
            assertEquals(listOf(4, 5), client.came().last())
            client.knock(CARL)
            assertEquals(2, client.came().size)
        }

    /** What breaks the draft's rules ends the stream alone. */
    @Test
    fun aBrokenRuleEndsTheStream() {
        val capsules =
            listOf(
                assign(3, BEN),
                assign(0, BEN),
                assignForAnyone(4),
                assignForAnyone(2),
                ack(2),
                capsule(0x11, listOf(4, 5, 1, 2, 3, 4, 5, 6)),
                capsule(0x11, emptyList()),
                capsule(0x12, listOf(0x40)),
                capsule(0x13, listOf(2, 0)),
                capsule(0x11, List(40) { 0 }),
            )
        for (wrong in capsules) {
            listening { client ->
                client.says(wrong)
                assertTrue(client.wasReset(Http3ErrorCode.MESSAGE_ERROR), "$wrong: ${client.stream.did}")
            }
        }
        for (wrong in listOf(listOf(0, 1), emptyList(), listOf(0x40), listOf(2), listOf(2, 4, 8, 8), listOf(2, 9) + List(30) { 1 })) {
            listening { client ->
                client.sendsRaw(wrong)
                assertTrue(client.wasReset(Http3ErrorCode.DATAGRAM_ERROR), "$wrong: ${client.stream.did}")
            }
        }
    }

    /** Section 9: a client may open all it may have at once; one that asks for more than is kept for it is given up. */
    @Test
    fun aClientThatAsksFasterThanItReadsIsGivenUp() {
        fun ids(many: Int) = (1..many).flatMap { assign(2L + 2 * it, at("8.8.8.8", 1_000 + it)) }
        listening { client ->
            client.says(ids(64))
            assertTrue(!client.wasReset(Http3ErrorCode.EXCESSIVE_LOAD), "as many as it may have")
        }
        listening { client ->
            client.says(ids(200))
            assertTrue(client.wasReset(Http3ErrorCode.EXCESSIVE_LOAD), "${client.stream.did}")
        }
    }

    @Test
    fun anUnknownContextOrPortZeroIsADropAndNoMore() =
        listening { client ->
            client.sendsRaw(listOf(8, 1))
            client.sendsRaw(listOf(2) + onWire(BEN).dropLast(2) + listOf(0, 0, 1))
            client.knock(BEN)
            client.sends(BEN, listOf(1))
            assertEquals(1, client.door.sent.size)
        }

    @Test
    fun theSocketsEndIsTheRelays() =
        listening { client ->
            client.door.dies(LinkFailures.networkGone)
            runCurrent()
            assertTrue(client.wasReset(Http3ErrorCode.CONNECT_ERROR), "${client.stream.did}")
        }

    /** One address the system does not take is that address's drop; the others go on. */
    @Test
    fun aDropOfTheSystemsEndsNothing() =
        listening { client ->
            client.knock(BEN)
            for (drop in listOf(DatagramSend.Dropped.PathGone, DatagramSend.Dropped.TooBig, DatagramSend.Dropped.Full)) {
                client.door.nextSend = drop
                client.sends(BEN, listOf(1))
            }
            client.door.nextSend = DatagramSend.Sent
            client.sends(BEN, listOf(1))
            assertEquals(1, client.door.sent.size)
        }

    @Test
    fun aRelayNobodyUsesEndsAfterItsOwnHour() =
        listening { client ->
            advanceTimeBy(59.minutes)
            assertTrue(EndpointDid.Finished !in client.stream.did, "a door waits longer than a tunnel")
            advanceTimeBy(2.minutes)
            assertTrue(EndpointDid.Finished in client.stream.did, "${client.stream.did}")
        }

    private fun refused(
        bytes: List<Int>,
        vararg answer: Pair<String, String>,
        use: UdpProxyUse = proxy(giving),
        opener: UdpRelayOpener = OpensDoors(),
        then: () -> Unit = {},
    ) = recordedTest {
        val rig = tunnelServer(use, OpensTarget(), relayOpener = opener)
        val client = rig.request(bytes)
        runCurrent()
        assertTrue(client.answered(*answer), "wanted ${answer.toList()}: ${client.did}")
        then()
        rig.end()
    }

    @Test
    fun aProxyGivesNoAddressUnlessTheAppSaysSo() {
        assertEquals(UdpRelayUse.Off, UdpProxyUse.On { UdpTunnelAdmit.Allow }.relay)
        refused(askForAny(), ":status" to "400", use = UdpProxyUse.On { UdpTunnelAdmit.Allow })
    }

    @Test
    fun aRequestForAnyoneSaysSoTwice() {
        refused(askForAny(more = emptyArray()), ":status" to "400")
        refused(askForAny(more = arrayOf("connect-udp-bind" to "?0")), ":status" to "400")
        refused(askForAny(path = "/.well-known/masque/udp/%2A/443/"), ":status" to "400")
    }

    @Test
    fun theRelaysOwnAdmissionIsAsked() {
        fun with(answer: UdpTunnelAdmit) = proxy(UdpRelayUse.On(UdpRelayAddress.V4(AT_PROXY), onePort) { answer })
        refused(askForAny(), ":status" to "407", use = with(UdpTunnelAdmit.Refuse(Status(407))))
        refused(askForAny(), ":status" to "500", use = proxy(UdpRelayUse.On(UdpRelayAddress.V4(AT_PROXY), onePort) { error("broken") }))
        // A named target asks the tunnels' admission, whatever field stands beside it.
        refused(connectUdp(more = arrayOf("connect-udp-bind" to "?1")), ":status" to "403")
    }

    @Test
    fun aRangeWithoutAFreePortIs503() =
        recordedTest {
            val ports = mutableListOf<Int>()
            val none =
                UdpRelayOpener { _, at, _ ->
                    ports += assertIs<LocalPort.At>(at.port).port.number
                    Outcome.failed(UdpNotBound(at, UdpBindError.AddressInUse(48)))
                }
            val range = UdpRelayPorts(Port(40_000), Port(40_009))
            val rig =
                tunnelServer(
                    proxy(UdpRelayUse.On(UdpRelayAddress.V4(AT_PROXY), range) { UdpTunnelAdmit.Allow }),
                    OpensTarget(),
                    relayOpener = none,
                )
            val client = rig.request(askForAny())
            runCurrent()
            assertTrue(
                client.answered(":status" to "503", "proxy-status" to "udp-proxy; error=connection_limit_reached"),
                "${client.did}",
            )
            assertEquals((40_000..40_009).toList(), ports.sorted(), "each once, and none outside")
            rig.end()
        }

    /** A relay takes the place of a tunnel in every limit of the proxy's. */
    @Test
    fun aRelayCountsAsATunnel() =
        recordedTest {
            val one = UdpTunnelLimits.Default.withConnection(UdpTunnelShare(1, UdpTunnelRate.Unlimited))
            val rig = tunnelServer(proxy(giving).withLimits(one), OpensTarget(), relayOpener = OpensDoors(ScriptedDoor(), ScriptedDoor()))
            val first = rig.request(askForAny())
            runCurrent()
            assertTrue(first.answered(*granted))
            val second = rig.request(askForAny(), id = 4)
            runCurrent()
            assertTrue(second.wroteBytes().size > 0 && !second.answered(*granted), "${second.did}")
            first.fin()
            runCurrent()
            val third = rig.request(askForAny(), id = 8)
            runCurrent()
            assertTrue(third.answered(*granted), "${third.did}")
            third.fin()
            runCurrent()
            rig.end()
        }

    private companion object {
        val UNLIMITED =
            UdpTunnelLimits.Default
                .withConnection(UdpTunnelShare(16, UdpTunnelRate.Unlimited))
                .withClient(UdpTunnelShare(16, UdpTunnelRate.Unlimited))
                .withProxy(UdpTunnelShare(16, UdpTunnelRate.Unlimited))
    }
}
