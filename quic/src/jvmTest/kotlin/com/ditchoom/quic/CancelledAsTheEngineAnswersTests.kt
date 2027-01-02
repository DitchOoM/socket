package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** A connect or bind cancelled as the engine answers closes what it was given: the caller never gets it, so nobody else could. */
class CancelledAsTheEngineAnswersTests {
    private var closes = 0

    /** A [T] that counts its closes; nothing else of it is used once the caller is cancelled. */
    private inline fun <reified T : Any> countingCloses(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, args ->
            when (method.name) {
                "closeAs", "closeAtBlockEnd", "closeAll" -> ShutdownReport.Clean.Confirmed.also { closes++ }
                "getPort" -> 4433
                "toString" -> "a ${T::class.simpleName} that counts its closes"
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args[0]
                else -> error("not expected: ${method.name}")
            }
        } as T

    private inner class AnswersThenCancels(
        private val caller: () -> Job,
    ) : QuicEngine {
        override val peerCertificates: PeerCertificateSupport get() = PeerCertificateSupport.Unavailable
        override val migration: MigrationSupport get() = MigrationSupport.Unavailable

        override suspend fun connect(
            to: Dial,
            options: QuicClientOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> =
            QuicConnect.Connected(countingCloses<QuicConnection>(), QuicCandidateRace.Unopposed(PEER)).also {
                caller().cancel()
            }

        override suspend fun serve(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<QuicConnection>> =
            QuicServe.Serving(countingCloses<QuicListener<QuicConnection>>()).also { caller().cancel() }

        override suspend fun serveEarly(
            at: BindTo,
            tls: QuicTlsConfig,
            options: QuicServerOptions,
            transport: TransportConfig,
        ): QuicServe<QuicListener<EarlyQuicConnection>> =
            QuicServe.Serving(countingCloses<QuicListener<EarlyQuicConnection>>()).also {
                caller().cancel()
            }
    }

    private val observed = TransportConfig.Default.observe(Quic.Info, Observer { })

    private fun cancelled(call: suspend (QuicEngine) -> Unit) =
        recordedTest {
            lateinit var caller: Job
            launch {
                caller = currentCoroutineContext().job
                call(AnswersThenCancels { caller })
            }.join()
            assertEquals(1, closes)
        }

    @Test
    fun aConnectClosesItsConnection() =
        cancelled { engine ->
            connectionScope {
                connectQuic(
                    engine,
                    Dial.Endpoints(PEER, emptyList(), Host("example.test")),
                    ALPN,
                    QuicClientOptions.Default,
                    observed,
                )
            }
        }

    @Test
    fun aBindClosesItsListener() =
        cancelled { engine ->
            connectionScope { bindQuic(engine, BindTo.Ephemeral, ALPN, TLS, config = observed) }
        }

    @Test
    fun aBindThatAcceptsEarlyDataClosesItsListener() =
        cancelled { engine ->
            connectionScope { bindQuic(engine, BindTo.Ephemeral, ALPN, TLS, EarlyData.Accepted, config = observed) }
        }

    private companion object {
        val ALPN = Alpn("test")
        val PEER = SocketAddress(IpAddress("192.0.2.1"), Port(443))
        val TLS = QuicTlsConfig.of(emptyIdentity())
    }
}
