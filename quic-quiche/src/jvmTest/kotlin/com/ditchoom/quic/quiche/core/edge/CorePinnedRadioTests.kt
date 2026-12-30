package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.leakkit.leaked
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.ServerMigration
import com.ditchoom.quic.quiche.QuicConfigCalls
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.SimQuicConfigCalls
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.answered
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.core.conn.MoveAsk
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.testkit.ScriptedNetworkMonitor
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.networkMonitorScript
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.network.withNetworkMonitor
import com.ditchoom.transport.network.withNetworks
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A choice of networks on the core that the default one is not in: where the runtime pins a radio, the connect's first socket is pinned to that
 * radio's network before it binds, the connection never moves off it, and the peer is told it will not move; where the
 * runtime pins none, the connect is refused typed before anything opens. A JVM test stands in for Android's radio source
 * with one whose pin is a JDK channel pin, as `Network.bindSocket` is.
 */
class CorePinnedRadioTests {
    private suspend fun connect(
        port: Int,
        options: QuicClientOptions,
        radios: RadioSource,
        networks: AllowedNetworks,
        loops: LoopSet = jdkLoops,
    ): CoreClient = pinnedConnect(port, options, radios, loops, networks)

    /** The JDK stack's loops, whose sockets a network-handle pin asks for the handle's network, as Android's engine pins it. */
    private val rig = RigLinks()
    private val jdkLoops = LoopSet(1, clock = realClock, stack = jdkStackOfThisRuntime(), links = rig::links)

    @AfterTest
    fun closeLoops() = jdkLoops.close()

    private fun quiche(test: suspend () -> Unit) = recordedBlocking { skipOnMissingNativeLib(CorePinnedRadioTests::class) { test() } }

    /** On the native stack a desktop `qnet` pins no network handle: the pinned connect fails typed, the request let go. */
    @Test
    fun aNetworkHandleTheDesktopQnetCannotPinFailsTheConnectTyped() =
        quiche {
            val native = testNetStack
            if (native !is NetStack.Native) {
                println("SKIPPED-VACUOUS: this run's stack is the JDK's")
                return@quiche
            }
            val nativeLoops = LoopSet(1, clock = realClock, stack = native)
            try {
                val handles =
                    FakeRadios(answer = { radio, _, radios ->
                        RadioAnswer.Attached(
                            SocketPin.Network(NetworkId.Link(radio, HANDLE), NetworkPin.Handle(HANDLE)),
                            radios.states,
                        )
                    })
                val failure =
                    assertFailsWith<TransportException> {
                        connect(
                            UNUSED_PORT,
                            coreTestOptions,
                            handles.source,
                            only(NetworkKind.Wifi),
                            nativeLoops,
                        )
                    }
                assertEquals(NetworkRefusal.CannotChoose, refusalOf(failure))
                assertEquals(1, handles.releases)
            } finally {
                nativeLoops.close()
            }
        }

    @Test
    fun aPinnedConnectOpensItsFirstSocketPinnedToItsRadioAndEchoes() =
        quiche {
            for (radio in listOf(NetworkKind.Wifi, NetworkKind.Cellular)) {
                withCoreEchoServer(realClock) { server ->
                    val radios = FakeRadios()
                    val client = connect(server.port, coreTestOptions, radios.source, only(radio))
                    assertEquals(listOf<NetworkKind.Radio>(radio), radios.asked, "the connect asks for its radio once")
                    assertEquals(
                        NetworkPin.Handle(RIG_HANDLE),
                        assertIs<NetworkBinding.To>(rig.bindings.first()).pin,
                        "the first socket asks for the radio's network",
                    )
                    val carried = client.parts.carried.read()
                    assertIs<SocketPin.Network>(carried.pin, "the socket that carries is pinned to the radio's network")
                    assertEquals(NetworkId.Link(radio, HANDLE), carried.network)
                    val payload = Random(radio.hashCode()).nextBytes(ECHO_BYTES)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /** The first dial of a process comes before the device's first word: it waits for that, and does not say that no network is here. */
    @Test
    fun aDialBeforeTheDevicesFirstWordWaitsForIt() =
        quiche {
            val device = ScriptedMonitor(NetworkId.Link(NetworkKind.Ethernet, 1L))
            device.state.value = NetworkState.Unknown
            val answer =
                coroutineScope {
                    val dial =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            answered {
                                connectOnTheCore(
                                    Dial("192.0.2.1", UNUSED_PORT),
                                    coreTestOptions,
                                    TransportConfig.Default
                                        .leaked()
                                        .withNetworks(only(NetworkKind.Cellular))
                                        .withNetworkMonitor { device },
                                    ConnectDeadline.after(RIG_WAIT, realClock.clocks),
                                    BufferPool.io,
                                    FakeRadios(answer = { _, _, _ -> RadioAnswer.Unavailable(NetworkRefusal.NotPermitted) }).source,
                                    jdkLoops,
                                )
                            }
                        }
                    device.names(NetworkId.Link(NetworkKind.Ethernet, 1L))
                    dial.await()
                }
            assertEquals(
                NetworkRefusal.NotPermitted,
                assertIs<QuicConnect.NoAllowedNetwork>(answer).failure.why,
                "it got as far as asking for mobile",
            )
        }

    /** QUIC's own default keeps a dial in the VPN; the app's word, in the config of one dial, lets that one go around it, as far as asking for mobile. */
    @Test
    fun aDialGoesAroundAVpnOnlyWithTheAppsWord() =
        quiche {
            val vpn = NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 1L)
            val config =
                TransportConfig.Default
                    .leaked()
                    .withNetworks(only(NetworkKind.Cellular))
                    .withNetworkMonitor { ScriptedMonitor(vpn) }
            for ((said, why, asked) in listOf(
                Triple(config, NetworkRefusal.BesideVpn, 0),
                Triple(config.withAroundVpn(AroundVpn.Never), NetworkRefusal.BesideVpn, 0),
                Triple(config.withAroundVpn(AroundVpn.Allowed), NetworkRefusal.NotPermitted, 1),
            )) {
                val radios = FakeRadios(answer = { _, _, _ -> RadioAnswer.Unavailable(NetworkRefusal.NotPermitted) })
                val answer =
                    answered {
                        connectOnTheCore(
                            Dial("192.0.2.1", UNUSED_PORT),
                            coreTestOptions,
                            said,
                            ConnectDeadline.after(RIG_WAIT, realClock.clocks),
                            BufferPool.io,
                            radios.source,
                            jdkLoops,
                        )
                    }
                assertEquals(why, assertIs<QuicConnect.NoAllowedNetwork>(answer).failure.why)
                assertEquals(asked, radios.asked.size, "radios asked for")
            }
        }

    @Test
    fun anUnpinnedConnectAsksForNoRadio() =
        quiche {
            for (policy in listOf(ClientMigration.Never, ClientMigration.WhenPossible)) {
                withCoreEchoServer(realClock) { server ->
                    val radios = FakeRadios()
                    val client = connect(server.port, coreTestOptions.withMigration(policy), radios.source, AllowedNetworks.All)
                    assertEquals(emptyList(), radios.asked, "$policy asked for a radio")
                    assertIs<SocketPin.Default>(
                        client.parts.carried
                            .read()
                            .pin,
                        "$policy",
                    )
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aPinnedConnectionRefusesToMoveOffItsRadio() =
        quiche {
            withCoreEchoServer(realClock) { server ->
                val client =
                    connect(server.port, coreTestOptions, FakeRadios().source, only(NetworkKind.Wifi))
                val asked = client.parts.migrate(PeerKey.v4(0, 0L), RttPrior.CONFIGURED, NetworkId.Unidentified)
                assertSame(MoveRefusal.Pinned, assertIs<MoveAsk.Refused>(asked).why)
                client.connection.close(QuicError.NoError)
            }
        }

    /** A radio with no network, or a pin the platform refuses, fails the connect typed, and the request is let go. */
    @Test
    fun aRadioWithNoPathFailsTheConnectTypedAndLetsTheRequestGo() =
        quiche {
            val unattached = FakeRadios(answer = { _, _, _ -> RadioAnswer.Unavailable(NetworkRefusal.NotPermitted) })
            val absent =
                assertFailsWith<TransportException> {
                    connect(UNUSED_PORT, coreTestOptions, unattached.source, only(NetworkKind.Cellular))
                }
            assertEquals(NetworkRefusal.NotPermitted, refusalOf(absent), "what the platform answered is what the dial says")
            assertEquals(1, unattached.releases, "an unanswered request is let go with the failed connect")

            val gone = DatagramRefusal.Pin.NetworkGone
            val refused = FakeRadios()
            val refusing = LoopSet(1, clock = realClock, stack = jdkStackOfThisRuntime(), links = RigLinks(gone)::links)
            val noPath =
                try {
                    assertFailsWith<TransportException> {
                        connect(
                            UNUSED_PORT,
                            coreTestOptions,
                            refused.source,
                            only(NetworkKind.Wifi),
                            refusing,
                        )
                    }
                } finally {
                    refusing.close()
                }
            assertEquals(NetworkRefusal.NoneIsHere, refusalOf(noPath))
            assertEquals(1, refused.releases, "the radio's request is let go with the failed connect")
        }

    /**
     * A peer told that nothing moves would answer no new socket of the radio's. Only a server tells it (RFC 9000, 18.2: a client's would bind a
     * server's new local address, which a server never takes), so a client that never moves says nothing and a server that forbids says it.
     */
    @Test
    fun onlyAServerThatForbidsAdvertisesIt() {
        assertEquals(false, disableActiveMigrationUnder(clientOptions.withMigration(ClientMigration.Never)))
        assertEquals(false, disableActiveMigrationUnder(clientOptions.withMigration(ClientMigration.WhenPossible)))
        assertEquals(true, disableActiveMigrationUnder(serverOptions.withMigration(ServerMigration.Forbidden)))
        assertEquals(false, disableActiveMigrationUnder(serverOptions.withMigration(ServerMigration.Allowed)))
    }

    /**
     * A network whose kind the device does not tell (a JVM on macOS or Windows; a JVM on Linux reads it from /sys/class/net, so the
     * device here is scripted, not the host's): a choice by kind is refused before a name is looked up or a socket opens.
     */
    @Test
    fun aNetworkOfNoToldKindRefusesTheConnectTyped() =
        recordedBlocking {
            assertSame(RadioSource.None, radioSourceOfThisRuntime)
            for (radio in listOf(NetworkKind.Wifi, NetworkKind.Cellular)) {
                val connect = connectQuicOnCoreForTest(Dial("name.invalid", UNUSED_PORT), only(radio))
                assertEquals(NetworkRefusal.KindUntold, assertIs<QuicConnect.NoAllowedNetwork>(connect).failure.why)
            }
        }

    private suspend fun connectQuicOnCoreForTest(
        to: Dial,
        networks: AllowedNetworks,
    ) = com.ditchoom.quic.quiche.connectQuicOnCore(
        to,
        QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test"))),
        TransportConfig.Default
            .leaked()
            .withNetworks(networks)
            .withNetworkMonitor { ScriptedNetworkMonitor(networkMonitorScript(initialState = onANetworkOfNoToldKind) {}) },
        5.seconds,
    )

    private val clientOptions = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))
    private val serverOptions = QuicServerOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))

    private fun disableActiveMigrationUnder(options: QuicOptions): Boolean {
        val written = mutableListOf<Boolean>()
        val calls =
            object : QuicConfigCalls by SimQuicConfigCalls(StubQuicheApi(), QuicheConfig(1L)) {
                override fun setDisableActiveMigration(v: Boolean) {
                    written += v
                }
            }
        applyQuicOptions(options, calls)
        return written.single()
    }

    private companion object {
        val onANetworkOfNoToldKind = NetworkState.Routable(NetworkId.Link(NetworkKind.Other("lan0"), 2), InternetAccess.Observed.Confirmed)
        const val HANDLE = 7L
        const val LOOPBACK = "127.0.0.1"
        const val UNUSED_PORT = 9
        const val ECHO_BYTES = 4096
        val WAIT = 10.seconds
    }
}
