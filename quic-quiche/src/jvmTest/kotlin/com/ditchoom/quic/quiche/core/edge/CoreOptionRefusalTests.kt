package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PinnedRadioRefusal
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRefusedException
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.trace.QlogBudget
import com.ditchoom.quic.trace.QlogDeclaration
import com.ditchoom.quic.trace.QlogDirectory
import com.ditchoom.quic.trace.QlogTarget
import com.ditchoom.quic.trace.QuicConnectionCapture
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceSink
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core connect or serve whose options carry a value the core cannot honour fails with the typed refusal that names the
 * option, before it resolves a route, opens a socket or binds one; and the application's trace factory is asked only on the
 * setup lane, never on the calling thread and never by a refused connect.
 */
class CoreOptionRefusalTests {
    /** Counts the routes asked for: a connect that opened anything has asked for one. */
    private val routesAsked = AtomicInteger()

    /** The threads the application's trace factory ran on. */
    private val factoryThreads = CopyOnWriteArrayList<Thread>()

    private val budgeted =
        QlogTarget.Budgeted(
            QlogDirectory(pathOf("/qlog"), QlogBudget.of((1L shl 20).bytes, 2, (1L shl 26).bytes, 4)) { },
            "conn",
        )

    private fun tracing(
        target: QlogTarget = QlogTarget.Off,
        declaration: QlogDeclaration = QlogDeclaration.NotBudgeted,
    ) = QuicTraceCapture.minting({
        factoryThreads.add(Thread.currentThread())
        QuicConnectionCapture(TraceSink { }, qlog = target)
    }, declaration)

    private suspend fun connectWith(options: QuicOptions) =
        coreConnect(
            mismatch = MismatchResponse.Fail,
            host = Host("127.0.0.1"),
            port = 9,
            identity = Host("localhost"),
            options = options,
            factory = leakedMemory(),
            api = platformQuicheApi(),
            deadline = ConnectDeadline.after(2.seconds, realClock.clocks),
            readPolicy = Deadline.Within(2.seconds),
            writePolicy = Deadline.Within(2.seconds),
            routeSource = {
                routesAsked.incrementAndGet()
                it.routeSourceAddress()
            },
            loops = realClock.loops,
        )

    private suspend fun serveWith(options: QuicOptions) =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = loopbackV4(),
            tls = platformTlsConfig(),
            options = options,
            factory = leakedMemory(),
            api = platformQuicheApi(),
            readPolicy = Deadline.Within(2.seconds),
            writePolicy = Deadline.Within(2.seconds),
            stack = testNetStack,
            config = ServerConfig(clocks = realClock.clocks),
            clock = realClock,
        )

    private fun refusedConnect(options: QuicOptions): QuicRefusal =
        recordedBlocking {
            var failure: QuicRefusal? = null
            skipOnMissingNativeLib(CoreOptionRefusalTests::class) {
                failure = assertFailsWith<QuicRefusedException> { connectWith(options) }.refusal
                assertEquals(0, routesAsked.get(), "a refused connect resolves no route and opens no socket")
            }
            failure ?: throw AssertionError("skipped")
        }

    private val traced get() = coreTestOptions.withTrace(Tracing.Captured(tracing()))

    @Test
    fun aConnectPinnedToARadioIsRefusedOnTheDesktopJvmWhichPinsNoRadio() {
        val refusal = refusedConnect(traced.withMigration(MigrationPolicy.Pinned(NetworkKind.Cellular)))
        assertEquals(QuicRefusal.Platform.RadioNotPinnable(NetworkKind.Cellular, PinnedRadioRefusal.EngineCannotPin), refusal)
        assertTrue(factoryThreads.isEmpty(), "a refused connect never asks the application's trace factory")
    }

    @Test
    fun aConnectAdvertisingAPayloadTheCoreCannotReceiveIsRefused() {
        val refusal = refusedConnect(traced.withMaxUdpPayloadSize(OVERSIZED.bytes))
        assertEquals<QuicRefusal>(QuicRefusal.Option.MaxUdpPayload.TooLarge(OVERSIZED.bytes, MAX_DATAGRAM.bytes), refusal)
        assertTrue(factoryThreads.isEmpty(), "a refused connect never asks the application's trace factory")
    }

    @Test
    fun aServeAdvertisingAPayloadTheCoreCannotReceiveIsRefusedBeforeItBinds() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreOptionRefusalTests::class) {
                val e = assertFailsWith<QuicRefusedException> { serveWith(traced.withMaxUdpPayloadSize(OVERSIZED.bytes)) }
                assertEquals<QuicRefusal>(QuicRefusal.Option.MaxUdpPayload.TooLarge(OVERSIZED.bytes, MAX_DATAGRAM.bytes), e.refusal)
                assertTrue(factoryThreads.isEmpty())
            }
        }

    @Test
    fun aConnectAdvertisingAPayloadBelowWhatEveryPathCarriesIsRefused() {
        val refusal = refusedConnect(traced.withMaxUdpPayloadSize(TINY.bytes))
        assertEquals<QuicRefusal>(QuicRefusal.Option.MaxUdpPayload.TooSmall(TINY.bytes, MIN_UDP_PAYLOAD.bytes), refusal)
        assertTrue(factoryThreads.isEmpty(), "a refused connect never asks the application's trace factory")
    }

    @Test
    fun aServeAdvertisingAPayloadBelowWhatEveryPathCarriesIsRefusedBeforeItBinds() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreOptionRefusalTests::class) {
                val e = assertFailsWith<QuicRefusedException> { serveWith(traced.withMaxUdpPayloadSize(TINY.bytes)) }
                assertEquals<QuicRefusal>(QuicRefusal.Option.MaxUdpPayload.TooSmall(TINY.bytes, MIN_UDP_PAYLOAD.bytes), e.refusal)
                assertTrue(factoryThreads.isEmpty())
            }
        }

    @Test
    fun aStandbyLinkIsRefusedBecauseTheCoreHoldsNone() {
        val refusal = refusedConnect(traced.withStandbyLink(StandbyLink.KeepCellularReady))
        assertEquals<QuicRefusal>(QuicRefusal.Platform.StandbyLinkNotHeld, refusal)
        assertTrue(factoryThreads.isEmpty(), "a refused connect never asks the application's trace factory")
    }

    @Test
    fun aDeclaredBudgetedQlogIsHonouredWithoutAskingTheFactory() {
        assertIs<OptionVerdict.Honoured>(
            verdictOn(coreTestOptions.withTrace(Tracing.Captured(tracing(budgeted, QlogDeclaration.Budgeted)))),
        )
        assertTrue(factoryThreads.isEmpty(), "a declared target is judged without minting a capture")
    }

    @Test
    fun theTraceFactoryOfAConnectThatSucceedsNeverRunsOnTheCallingThread() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreOptionRefusalTests::class) {
                val caller = Thread.currentThread()
                withCoreEchoServer(realClock) { server ->
                    val client =
                        connectCore(
                            realClock,
                            server.port,
                            options = coreTestOptions.withTrace(Tracing.Captured(tracing())),
                            loops = realClock.loops,
                        )
                    client.connection.close(QuicError.NoError)
                }
                assertEquals(1, factoryThreads.size)
                assertNotEquals(caller, factoryThreads[0])
            }
        }

    @Test
    fun aServePinnedToARadioIsRefusedBeforeItBinds() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreOptionRefusalTests::class) {
                val e =
                    assertFailsWith<QuicRefusedException> {
                        serveWith(traced.withMigration(MigrationPolicy.Pinned(NetworkKind.Wifi)))
                    }
                assertEquals<QuicRefusal>(
                    QuicRefusal.Platform.RadioNotPinnable(NetworkKind.Wifi, PinnedRadioRefusal.EngineCannotPin),
                    e.refusal,
                )
                assertTrue(factoryThreads.isEmpty())
            }
        }

    @Test
    fun aServeWithAStandbyLinkIsRefusedBecauseTheCoreHoldsNone() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreOptionRefusalTests::class) {
                val e =
                    assertFailsWith<QuicRefusedException> {
                        serveWith(
                            coreTestOptions.withStandbyLink(StandbyLink.KeepCellularReady),
                        )
                    }
                assertEquals<QuicRefusal>(QuicRefusal.Platform.StandbyLinkNotHeld, e.refusal)
            }
        }

    @Test
    fun anIdleServeMintsNoCapture() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreOptionRefusalTests::class) {
                serveWith(coreTestOptions.withTrace(Tracing.Captured(tracing()))).close()
                assertTrue(factoryThreads.isEmpty(), "a server asks the factory only as it accepts a connection")
            }
        }

    /**
     * Every [QuicOptions] property is accounted for below: decided by [verdictOn] (refused for some value), honoured by
     * the core's setup. A property added to [QuicOptions] fails here until it is placed.
     */
    @Test
    fun everyQuicOptionsPropertyIsPlacedAsDecidedOrHonoured() {
        val decided =
            setOf(
                "migration",
                "standbyLink",
                "trace",
                "maxUdpPayloadSize",
                "keepAlive",
                "idleTimeout",
                "certificateCheck",
                "trust",
                "trustedCaCertificatesPem",
                "appleTrustSource",
            )
        val honoured =
            setOf(
                "applicationProtocols",
                "flowControl",
                "congestionControl",
                "pacing",
                "closeLinger",
                "initialCongestionWindow",
                "activeConnectionIdLimit",
                "serverCertificateHashes",
                "certificateHashVerification",
                "pmtuDiscovery",
                "earlyData",
                "grease",
                "datagrams",
                "resumption",
                "serverCertVerifiers",
                "handshakePacing",
                "handshakePolicy",
                "udpBatching",
                "sessionStore",
                "incomingStreams",
                "abortCodes",
                "acceptQueue",
            )
        val declared =
            QuicOptions::class.java.declaredFields
                .filterNot {
                    java.lang.reflect.Modifier
                        .isStatic(it.modifiers)
                } // Companion, Default
                .map { it.name }
                .toSet()
        assertEquals(declared, decided + honoured, "options not placed, or placed but gone")
    }

    private companion object {
        /** One byte past a jumbo frame's datagram, the most the core receives. */
        const val OVERSIZED = 9001
        const val TINY = 1199
    }
}
