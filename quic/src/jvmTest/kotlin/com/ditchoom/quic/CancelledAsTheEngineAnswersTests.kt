package com.ditchoom.quic

import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.IpFamily
import com.ditchoom.transport.ResolvedAddress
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
                "close", "closeAll" -> Unit.also { closes++ }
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

        override suspend fun connect(
            peer: QuicPeer,
            options: QuicOptions,
            transport: TransportConfig,
            timeout: Duration,
        ): QuicConnect<QuicConnection> =
            QuicConnect.Connected(countingCloses<QuicConnection>(), QuicCandidateRace.Unopposed(PEER)).also {
                caller().cancel()
            }

        override suspend fun <R> connect(
            peer: QuicPeer,
            options: QuicOptions,
            transport: TransportConfig,
            timeout: Duration,
            block: suspend (QuicConnection) -> R,
        ): QuicConnect<R> = error("the block form closes its own")

        override suspend fun serve(
            port: Int,
            host: String,
            tls: QuicTlsConfig,
            options: QuicOptions,
        ): QuicServe<QuicListener> = QuicServe.Serving(countingCloses<QuicListener>()).also { caller().cancel() }

        override suspend fun <R> serve(
            port: Int,
            host: String,
            tls: QuicTlsConfig,
            options: QuicOptions,
            block: suspend (QuicListener) -> R,
        ): QuicServe<R> = error("the block form closes its own")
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
            connectionScope { connectQuic(engine, QuicPeer.Candidates(listOf(PEER), "example.test"), ALPN, QuicOptions.Default, observed) }
        }

    @Test
    fun aBindClosesItsListener() = cancelled { engine -> connectionScope { bindQuic(engine, 0, ALPN, TLS, config = observed) } }

    private companion object {
        val ALPN = Alpn("test")
        val PEER = QuicCandidate(ResolvedAddress("192.0.2.1", IpFamily.V4), 443)
        val TLS = QuicTlsConfig(certChainPath = "cert.pem", privKeyPath = "key.pem")
    }
}
