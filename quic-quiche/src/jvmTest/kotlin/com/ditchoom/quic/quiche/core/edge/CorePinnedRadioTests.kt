package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.leakkit.leaked
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PinnedRadioRefusal
import com.ditchoom.quic.PinnedRadioUnavailable
import com.ditchoom.quic.PinnedRadioUnavailableException
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.LinkSocketRefused
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.QuicConfigCalls
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.SimQuicConfigCalls
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.core.conn.MoveAsk
import com.ditchoom.quic.quiche.core.conn.MoveRefusal
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.PinHandle
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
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
 * [MigrationPolicy.Pinned] on the core: where the runtime pins a radio, the connect's first socket is pinned to that
 * radio's network before it binds, the connection never moves off it, and the peer is told it will not move; where the
 * runtime pins none, the connect is refused typed before anything opens. A JVM test stands in for Android's radio source
 * with one whose pin is a JDK channel pin, as `Network.bindSocket` is.
 */
class CorePinnedRadioTests {
    private suspend fun connect(
        port: Int,
        options: QuicOptions,
        radios: RadioSource,
        loops: LoopSet = jdkLoops,
    ): CoreClient = pinnedConnect(port, options, radios, loops)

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
                            SocketPin.Network(NetworkId.Link(radio, HANDLE), PinHandle.NetworkHandle(HANDLE)),
                            radios.states,
                        )
                    })
                val failure =
                    assertFailsWith<PinnedRadioUnavailableException> {
                        connect(
                            UNUSED_PORT,
                            coreTestOptions.withMigration(MigrationPolicy.Pinned(NetworkKind.Wifi)),
                            handles.source,
                            nativeLoops,
                        )
                    }
                assertIs<PinnedRadioUnavailable.NoPath>(failure.reason)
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
                    val client = connect(server.port, coreTestOptions.withMigration(MigrationPolicy.Pinned(radio)), radios.source)
                    assertEquals(listOf<NetworkKind.Radio>(radio), radios.asked, "the connect asks for its radio once")
                    assertEquals(NetworkBinding.Handle(RIG_HANDLE), rig.bindings.first(), "the first socket asks for the radio's network")
                    val carried = client.parts.carried.read()
                    assertIs<SocketPin.Network>(carried.pin, "the socket that carries is pinned to the radio's network")
                    assertEquals(NetworkId.Link(radio, HANDLE), carried.network)
                    val payload = Random(radio.hashCode()).nextBytes(ECHO_BYTES)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun anUnpinnedConnectAsksForNoRadio() =
        quiche {
            for (policy in listOf(MigrationPolicy.Forbidden, MigrationPolicy.Manual, MigrationPolicy.Automatic)) {
                withCoreEchoServer(realClock) { server ->
                    val radios = FakeRadios()
                    val client = connect(server.port, coreTestOptions.withMigration(policy), radios.source)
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
                    connect(server.port, coreTestOptions.withMigration(MigrationPolicy.Pinned(NetworkKind.Wifi)), FakeRadios().source)
                val asked = client.parts.migrate(PathKey(4, 0, 0L, 0L), RttPrior.CONFIGURED, NetworkId.Unidentified)
                assertSame(MoveRefusal.Pinned, assertIs<MoveAsk.Refused>(asked).why)
                client.connection.close(QuicError.NoError)
            }
        }

    /** A radio with no network, or a pin the platform refuses, fails the connect typed, and the request is let go. */
    @Test
    fun aRadioWithNoPathFailsTheConnectTypedAndLetsTheRequestGo() =
        quiche {
            val unattached = FakeRadios(answer = { _, _, _ -> RadioAnswer.Unavailable(PinnedRadioUnavailable.NotAttached(WAIT)) })
            val absent =
                assertFailsWith<PinnedRadioUnavailableException> {
                    connect(UNUSED_PORT, coreTestOptions.withMigration(MigrationPolicy.Pinned(NetworkKind.Cellular)), unattached.source)
                }
            assertEquals(NetworkKind.Cellular, absent.radio)
            assertEquals(PinnedRadioUnavailable.NotAttached(WAIT), absent.reason)
            assertEquals(1, unattached.releases, "an unanswered request is let go with the failed connect")

            val gone = DatagramRefusal.Pin.NetworkGone
            val refused = FakeRadios()
            val refusing = LoopSet(1, clock = realClock, stack = jdkStackOfThisRuntime(), links = RigLinks(gone)::links)
            val noPath =
                try {
                    assertFailsWith<PinnedRadioUnavailableException> {
                        connect(
                            UNUSED_PORT,
                            coreTestOptions.withMigration(MigrationPolicy.Pinned(NetworkKind.Wifi)),
                            refused.source,
                            refusing,
                        )
                    }
                } finally {
                    refusing.close()
                }
            assertSame(gone, assertIs<LinkSocketRefused>(assertIs<PinnedRadioUnavailable.NoPath>(noPath.reason).cause).refusal)
            assertEquals(1, refused.releases, "the radio's request is let go with the failed connect")
        }

    @Test
    fun aPinnedConnectionAdvertisesDisableActiveMigration() {
        assertEquals(true, disableActiveMigrationUnder(MigrationPolicy.Pinned(NetworkKind.Wifi)))
        assertEquals(true, disableActiveMigrationUnder(MigrationPolicy.Forbidden))
        assertEquals(false, disableActiveMigrationUnder(MigrationPolicy.Automatic))
    }

    /** The desktop JVM pins no radio: it says so, and a pinned connect is refused typed before a socket opens. */
    @Test
    fun theDesktopJvmPinsNoRadioAndRefusesAPinnedConnectTyped() =
        recordedBlocking {
            assertSame(RadioSource.None, radioSourceOfThisRuntime)
            for (radio in listOf(NetworkKind.Wifi, NetworkKind.Cellular)) {
                val connect =
                    connectQuicOnCoreForTest(
                        QuicOptions.Default
                            .withApplicationProtocols(
                                listOf(ApplicationProtocol("test")),
                            ).withMigration(MigrationPolicy.Pinned(radio)),
                    )
                assertEquals<QuicRefusal>(
                    QuicRefusal.Platform.RadioNotPinnable(radio, PinnedRadioRefusal.EngineCannotPin),
                    assertIs<QuicConnect.Refused>(connect).refusal,
                )
            }
        }

    /** A radio the runtime cannot pin, and a connection on a lent channel, are refused typed by the verdict. */
    @Test
    fun theVerdictRefusesARadioTheRuntimeCannotPinAndALentChannel() {
        val wifiOnly = RadioSource.Pinnable(setOf(NetworkKind.Wifi)) { throw AssertionError("a verdict asks no radio") }
        val pinned = { radio: NetworkKind.Radio ->
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test"))).withMigration(MigrationPolicy.Pinned(radio))
        }
        assertSame(OptionVerdict.Honoured, verdictOn(pinned(NetworkKind.Wifi), radios = wifiOnly))
        assertEquals(
            QuicRefusal.Platform.RadioNotPinnable(NetworkKind.Cellular, PinnedRadioRefusal.EngineCannotPin),
            assertIs<OptionVerdict.Refused>(verdictOn(pinned(NetworkKind.Cellular), radios = wifiOnly)).refusal,
        )
        assertSame(OptionVerdict.Honoured, ClientRide.OwnSocket.pinVerdict(MigrationPolicy.Pinned(NetworkKind.Wifi)))
    }

    private suspend fun connectQuicOnCoreForTest(options: QuicOptions) =
        com.ditchoom.quic.quiche.connectQuicOnCore(
            Dial(LOOPBACK, UNUSED_PORT),
            options,
            TransportConfig.Default.leaked(),
            5.seconds,
        )

    private fun disableActiveMigrationUnder(policy: MigrationPolicy): Boolean {
        val written = mutableListOf<Boolean>()
        val calls =
            object : QuicConfigCalls by SimQuicConfigCalls(StubQuicheApi(), QuicheConfig(1L)) {
                override fun setDisableActiveMigration(v: Boolean) {
                    written += v
                }
            }
        applyQuicOptions(
            QuicOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test"))).withMigration(policy),
            calls,
            QuicRole.Client,
        )
        return written.single()
    }

    private companion object {
        const val HANDLE = 7L
        const val LOOPBACK = "127.0.0.1"
        const val UNUSED_PORT = 9
        const val ECHO_BYTES = 4096
        val WAIT = 10.seconds
    }
}
