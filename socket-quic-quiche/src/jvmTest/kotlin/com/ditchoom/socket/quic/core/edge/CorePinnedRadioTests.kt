package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.PinnedRadioRefusal
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.PinnedRadioUnavailableException
import com.ditchoom.socket.quic.QuicConfigCalls
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.QuicRole
import com.ditchoom.socket.quic.QuicheConfig
import com.ditchoom.socket.quic.SimQuicConfigCalls
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.applyQuicOptions
import com.ditchoom.socket.quic.core.conn.AccessGuard
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.conn.MoveAsk
import com.ditchoom.socket.quic.core.conn.MoveRefusal
import com.ditchoom.socket.quic.core.demux.withCoreEchoServer
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.quic.core.ready.jdkStackOfThisRuntime
import com.ditchoom.socket.quic.core.ready.netStackOfThisRuntime
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.quic.core.udp.PinHandle
import com.ditchoom.socket.quic.core.udp.Pinning
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.Thrown
import com.ditchoom.socket.quic.loadQuicheApi
import com.ditchoom.socket.quic.skipOnMissingNativeLib
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/**
 * [MigrationPolicy.Pinned] on the core: where the runtime pins a radio, the connect's first socket is pinned to that
 * radio's network before it binds, the connection never moves off it, and the peer is told it will not move; where the
 * runtime pins none, the connect is refused typed before anything opens. A JVM test stands in for Android's radio source
 * with one whose pin is a JDK channel pin, as `Network.bindSocket` is.
 */
class CorePinnedRadioTests {
    /** A radio source that records what it was asked, pins each channel through [pinning], and counts its releases. */
    private class FakeRadios(
        private val pinning: (java.nio.channels.DatagramChannel) -> Pinning = { Pinning.Pinned },
        private val answer: (NetworkKind.Radio, SocketPin.Network) -> RadioTaken = { _, pin -> RadioTaken.Attached(pin) {} },
    ) {
        val asked = ArrayList<NetworkKind.Radio>()

        /** Whether each channel pinned was still unbound, in order. */
        val pinnedUnbound = ArrayList<Boolean>()
        var releases = 0

        val source =
            RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { radio, _ ->
                asked += radio
                val pin =
                    SocketPin.Network(
                        NetworkId.Link(radio, HANDLE),
                        PinHandle.Channel { channel ->
                            pinnedUnbound += channel.localAddress == null
                            pinning(channel)
                        },
                    )
                when (val taken = answer(radio, pin)) {
                    is RadioTaken.Attached -> RadioTaken.Attached(taken.pin) { releases++ }
                    is RadioTaken.Unavailable -> taken
                }
            }
    }

    private suspend fun connect(
        port: Int,
        options: QuicOptions,
        radios: RadioSource,
        loops: LoopSet = jdkLoops,
    ): CoreClient =
        onIo {
            coreConnect(
                loops = loops,
                mismatch = MismatchResponse.Fail,
                host = LOOPBACK,
                port = port,
                serverName = "localhost",
                options = options,
                factory = BufferFactory.Default,
                api = loadQuicheApi(),
                timeout = WAIT,
                readPolicy = ReadPolicy.Bounded(WAIT),
                writePolicy = WritePolicy.Bounded(WAIT),
                flight = TEST_FLIGHT,
                access = AccessGuard.Unguarded,
                radios = radios,
            )
        }

    /** The JDK stack's loops, whose sockets a channel pin pins, as Android's JDK stack pins with `Network.bindSocket`. */
    private val jdkLoops = LoopSet(1, stack = jdkStackOfThisRuntime())

    @AfterTest
    fun closeLoops() = jdkLoops.close()

    private fun quiche(test: suspend () -> Unit) = runBlocking { skipOnMissingNativeLib(CorePinnedRadioTests::class) { test() } }

    /** On the native stack a desktop `qnet` pins no network handle: the pinned connect fails typed, the request let go. */
    @Test
    fun aNetworkHandleTheDesktopQnetCannotPinFailsTheConnectTyped() =
        quiche {
            val native = netStackOfThisRuntime
            if (native !is NetStack.Native) {
                println("SKIPPED-VACUOUS: this run's stack is the JDK's")
                return@quiche
            }
            val nativeLoops = LoopSet(1, stack = native)
            try {
                var releases = 0
                val handles =
                    RadioSource.Pinnable(setOf(NetworkKind.Wifi)) { radio, _ ->
                        RadioTaken.Attached(
                            SocketPin.Network(NetworkId.Link(radio, HANDLE), PinHandle.NetworkHandle(HANDLE)),
                        ) { releases++ }
                    }
                val failure =
                    assertFailsWith<PinnedRadioUnavailableException> {
                        connect(
                            UNUSED_PORT,
                            coreTestOptions.copy(migration = MigrationPolicy.Pinned(NetworkKind.Wifi)),
                            handles,
                            nativeLoops,
                        )
                    }
                assertIs<PinnedRadioUnavailable.NoPath>(failure.reason)
                assertEquals(1, releases)
            } finally {
                nativeLoops.close()
            }
        }

    @Test
    fun aPinnedConnectOpensItsFirstSocketPinnedToItsRadioAndEchoes() =
        quiche {
            for (radio in listOf(NetworkKind.Wifi, NetworkKind.Cellular)) {
                withCoreEchoServer { server ->
                    val radios = FakeRadios()
                    val client = connect(server.port, coreTestOptions.copy(migration = MigrationPolicy.Pinned(radio)), radios.source)
                    assertEquals(listOf<NetworkKind.Radio>(radio), radios.asked, "the connect asks for its radio once")
                    assertEquals(listOf(true), radios.pinnedUnbound, "the first socket is pinned once, before it binds")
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
                withCoreEchoServer { server ->
                    val radios = FakeRadios()
                    val client = connect(server.port, coreTestOptions.copy(migration = policy), radios.source)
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
            withCoreEchoServer { server ->
                val client =
                    connect(server.port, coreTestOptions.copy(migration = MigrationPolicy.Pinned(NetworkKind.Wifi)), FakeRadios().source)
                val asked = client.parts.migrate(PathKey(4, 0, 0L, 0L), RttPrior.CONFIGURED, NetworkId.Unidentified)
                assertSame(MoveRefusal.Pinned, assertIs<MoveAsk.Refused>(asked).why)
                client.connection.close(QuicError.NoError)
            }
        }

    /** A radio with no network, or a pin the platform refuses, fails the connect typed, and the request is let go. */
    @Test
    fun aRadioWithNoPathFailsTheConnectTypedAndLetsTheRequestGo() =
        quiche {
            val unattached = FakeRadios(answer = { _, _ -> RadioTaken.Unavailable(PinnedRadioUnavailable.NotAttached(WAIT)) })
            val absent =
                assertFailsWith<PinnedRadioUnavailableException> {
                    connect(UNUSED_PORT, coreTestOptions.copy(migration = MigrationPolicy.Pinned(NetworkKind.Cellular)), unattached.source)
                }
            assertEquals(NetworkKind.Cellular, absent.radio)
            assertEquals(PinnedRadioUnavailable.NotAttached(WAIT), absent.reason)

            val gone = IOException("network gone")
            val refused = FakeRadios(pinning = { Pinning.Refused(Thrown(gone)) })
            val noPath =
                assertFailsWith<PinnedRadioUnavailableException> {
                    connect(UNUSED_PORT, coreTestOptions.copy(migration = MigrationPolicy.Pinned(NetworkKind.Wifi)), refused.source)
                }
            assertSame(gone, assertIs<PinnedRadioUnavailable.NoPath>(noPath.reason).cause)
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
        runBlocking {
            assertSame(RadioSource.None, radioSourceOfThisRuntime)
            for (radio in listOf(NetworkKind.Wifi, NetworkKind.Cellular)) {
                val connect =
                    connectQuicOnCoreForTest(QuicOptions(alpnProtocols = listOf("test"), migration = MigrationPolicy.Pinned(radio)))
                assertEquals<QuicRefusal>(
                    QuicRefusal.RadioNotPinnable(radio, PinnedRadioRefusal.EngineCannotPin),
                    assertIs<QuicConnect.Refused>(connect).refusal,
                )
            }
        }

    /** A radio the runtime cannot pin, and a connection on a lent channel, are refused typed by the verdict. */
    @Test
    fun theVerdictRefusesARadioTheRuntimeCannotPinAndALentChannel() {
        val wifiOnly = RadioSource.Pinnable(setOf(NetworkKind.Wifi)) { _, _ -> throw AssertionError("a verdict asks no radio") }
        val pinned = { radio: NetworkKind.Radio -> QuicOptions(alpnProtocols = listOf("test"), migration = MigrationPolicy.Pinned(radio)) }
        assertSame(OptionVerdict.Honoured, verdictOn(pinned(NetworkKind.Wifi), radios = wifiOnly))
        assertEquals(
            QuicRefusal.RadioNotPinnable(NetworkKind.Cellular, PinnedRadioRefusal.EngineCannotPin),
            assertIs<OptionVerdict.Refused>(verdictOn(pinned(NetworkKind.Cellular), radios = wifiOnly)).refusal,
        )
        assertSame(OptionVerdict.Honoured, ClientRide.OwnSocket.pinVerdict(MigrationPolicy.Pinned(NetworkKind.Wifi)))
    }

    private suspend fun connectQuicOnCoreForTest(options: QuicOptions) =
        com.ditchoom.socket.quic.connectQuicOnCore(
            QuicPeer.Named(LOOPBACK, UNUSED_PORT),
            options,
            TransportConfig(),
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
        applyQuicOptions(QuicOptions(alpnProtocols = listOf("test"), migration = policy), calls, QuicRole.Client)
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
