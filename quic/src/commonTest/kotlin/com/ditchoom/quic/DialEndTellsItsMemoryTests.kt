@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalQuicApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.Buffers
import com.ditchoom.transport.BuffersEnded
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** A QUIC dial that ends with no connection tells, once, what it took from its memory and did not give back. */
class DialEndTellsItsMemoryTests {
    /** An engine whose dial takes a buffer through the config it was given, never gives it back, and then ends as [ending] says. */
    private class LeakingEngine(
        private val ending: suspend () -> QuicConnect<Nothing>,
    ) : QuicEngine {
        override val peerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
        override val migration: MigrationSupport get() = MigrationSupport.Unavailable

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> {
            transport.bufferFactory.allocate(LEAKED)
            return ending()
        }

        override suspend fun serve(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<QuicConnection>> = error("not dialled")

        override suspend fun serveEarly(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<EarlyQuicConnection>> = error("not dialled")
    }

    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)
    private val observedConfig = TransportConfig.Default.observe(Buffers.Info, recorder)
    private val config get() = observedConfig
    private val peer = Dial("example.test", 443)
    private val alpn = Alpn("test")

    private fun ends() =
        recorder
            .recording()
            .of(Buffers)
            .map { it.fact }
            .filterIsInstance<BuffersEnded>()

    private fun assertToldOnceWithTheLeak() {
        val ended = ends().single()
        assertEquals(1L, ended.stillOut.count)
        assertEquals(LEAKED, ended.stillOut.bytes)
    }

    private val endings: Map<String, suspend () -> QuicConnect<Nothing>> =
        mapOf(
            "refused" to {
                QuicConnect.Refused(QuicRefusal.Option.MaxUdpPayload.TooSmall(100.bytes, 1200.bytes))
            },
            "nameNotResolved" to {
                val name = Host("example.test") as Host.Name
                QuicConnect.NameNotResolved(TransportFailure.UnknownHost.ResolveFailed(name, ResolveFailure.TimedOut))
            },
            "failed" to { QuicConnect.Failed(QuicConnectionEnd.Network.Gone.NoPathLeft) },
        )

    @Test
    fun aDialThatEndsWithNoConnectionTellsItsLeakOnceInTheConnectionForm() =
        recordedTest {
            for ((name, ending) in endings) {
                val before = ends().size
                connectionScope { connectQuic(LeakingEngine(ending), peer, alpn, QuicClientOptions.Default, observedConfig) }
                assertEquals(before + 1, ends().size, name)
            }
            assertEquals(endings.size, ends().size)
            assertEquals(1L, ends().first().stillOut.count)
        }

    @Test
    fun aDialThatEndsWithNoConnectionTellsItsLeakOnceInTheBlockForm() =
        recordedTest {
            for ((name, ending) in endings) {
                val before = ends().size
                connectQuic(LeakingEngine(ending), peer, alpn, QuicClientOptions.Default, config) { }
                assertEquals(before + 1, ends().size, name)
            }
            assertToldOnceWithTheLeakAt(0)
        }

    private fun assertToldOnceWithTheLeakAt(index: Int) {
        val ended = ends()[index]
        assertEquals(1L, ended.stillOut.count)
        assertEquals(LEAKED, ended.stillOut.bytes)
    }

    @Test
    fun aDialThatIsCancelledTellsItsLeakOnceInTheConnectionForm() =
        recordedTest {
            val dial =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    connectionScope {
                        connectQuic(
                            LeakingEngine { awaitCancellation() },
                            peer,
                            alpn,
                            QuicClientOptions.Default,
                            observedConfig,
                        )
                    }
                }
            runCurrent()
            assertEquals(0, ends().size, "still dialing")
            dial.cancel()
            dial.join()
            assertToldOnceWithTheLeak()
        }

    @Test
    fun aDialThatIsCancelledTellsItsLeakOnceInTheBlockForm() =
        recordedTest {
            val dial =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    connectQuic(LeakingEngine { awaitCancellation() }, peer, alpn, QuicClientOptions.Default, config) { }
                }
            runCurrent()
            assertEquals(0, ends().size, "still dialing")
            dial.cancel()
            dial.join()
            assertToldOnceWithTheLeak()
        }

    private companion object {
        val LEAKED: ByteCount = 100.bytes
    }
}
