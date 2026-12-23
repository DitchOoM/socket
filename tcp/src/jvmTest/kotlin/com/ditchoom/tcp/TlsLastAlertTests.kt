@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.Clocks
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.MinimumTlsVersion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import java.security.Provider
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A side that ends a handshake says why before it closes: the alert its engine made leaves with the failure, so the peer reads a reason
 * and not a cut connection. Our handler against a bare engine in memory; what the engine opened is the proof that the alert was on the wire.
 */
class TlsLastAlertTests {
    /** The peer of our handler: a bare engine, answered in memory. */
    private class Peer(
        val engine: SSLEngine,
    ) {
        /** What the engine threw when it met our alert. */
        var heard: SSLException? = null
        val wire = ArrayList<ByteArray>()
        private val unread = ByteBuffer.allocate(1 shl 16).apply { limit(0) }
        private val sink = ByteBuffer.allocate(1 shl 15)

        /** What the engine has to say, once it took everything of ours it can. */
        fun flight(): ByteArray {
            val out = ByteBuffer.allocate(1 shl 16)
            while (heard == null && step(out)) Unit
            return ByteArray(out.position()).also { out.flip().get(it) }
        }

        /** One step of the engine; false once it waits for us. */
        private fun step(out: ByteBuffer): Boolean =
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> {
                    (engine.delegatedTask ?: error("a task was asked for")).run()
                    true
                }
                HandshakeStatus.NEED_WRAP -> engine.wrap(ByteBuffer.allocate(0), out).bytesProduced() > 0
                else ->
                    try {
                        unread.hasRemaining() && engine.unwrap(unread, sink).bytesConsumed() > 0
                    } catch (e: SSLException) {
                        heard = e
                        false
                    }
            }

        fun takes(bytes: ByteArray) {
            wire += bytes
            unread.compact().put(bytes).flip()
        }

        /** Takes the last of what we sent; what the engine made of it is in [heard]. */
        fun hearsTheEnd() {
            flight()
        }
    }

    private fun handlerAgainst(
        peer: Peer,
        side: TlsSide,
        config: TlsConfig,
        provider: Provider?,
        clock: Clock = Clocks.System.monotonic,
        write: suspend (ByteArray) -> Unit = { peer.takes(it) },
    ): JvmTlsHandler {
        val factory = BufferFactory.managed()
        return JvmTlsHandler(
            config = config,
            side = side,
            rawRead = { room, _ ->
                val flight = peer.flight()
                if (flight.isEmpty()) throw TransportException(TransportFailure.Closed.EndOfStream)
                room.room().byteBuffer.put(flight)
                flight.size
            },
            rawWrite = { from, _ ->
                val bytes = ByteArray(from.byteBuffer.remaining()).also { from.byteBuffer.get(it) }
                write(bytes)
                bytes.size
            },
            bufferFactory = factory,
            plaintexts = plaintextsOf(factory),
            ciphertextBytes = 1 shl 16,
            engineFor = { made -> if (provider == null) made else foreignClient(provider, made) },
            clock = clock,
            answerWithin = Duration.INFINITE,
        )
    }

    /** The engine of [provider] that checks chains against no root, so it refuses every server. */
    private fun foreignClient(
        provider: Provider,
        made: SSLEngine,
    ): SSLEngine =
        SSLContext
            .getInstance("TLS", provider)
            .apply { init(null, arrayOf(TrustNone), null) }
            .createSSLEngine("names.test", 443)
            .apply {
                useClientMode = true
                enabledProtocols = made.enabledProtocols.filter { it in supportedProtocols }.toTypedArray()
            }

    /** Our client refuses the server's chain: the server reads the alert, with either engine and version. */
    @Test
    fun aServerWeRefuseReadsTheAlert() {
        for ((name, provider) in listOf("JDK" to null, "Conscrypt" to Conscrypt.newProvider())) {
            for (version in listOf("TLSv1.3", "TLSv1.2")) {
                val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
                server.enabledProtocols = arrayOf(version)
                val peer = Peer(server)
                val client = handlerAgainst(peer, TlsSide.Client(Host("names.test"), Port(443)), TlsConfig.Default, provider)
                val thrown = assertFailsWith<TransportException>("$name $version") { runBlocking { client.handshake(10.seconds) } }
                assertIs<TransportFailure.Tls.ServerCertificateRejected>(thrown.failure, "$name $version: ${thrown.failure}")
                peer.hearsTheEnd()
                val heard = peer.heard ?: error("$name $version: the server read no alert")
                assertTrue("certificate" in heard.message.orEmpty(), "$name $version: ${heard.message}")
            }
        }
    }

    /** Our server refuses a client: for its protocols, its version, or the certificate it does not have. The client reads which. */
    @Test
    fun aClientWeRefuseReadsTheAlert() {
        class Row(
            val alert: String,
            val version: String,
            val server: TlsServerConfig,
            val offers: String?,
        )
        val tls = TlsServerConfig.of(testServerIdentity())
        val rows =
            listOf(
                Row("no_application_protocol", "TLSv1.3", tls.withApplicationProtocols(ApplicationProtocol("h2")), "other"),
                Row("no_application_protocol", "TLSv1.2", tls.withApplicationProtocols(ApplicationProtocol("h2")), "other"),
                Row("protocol_version", "TLSv1.2", tls.withMinimumVersion(MinimumTlsVersion.Tls13), null),
                Row("certificate", "TLSv1.3", serverRequiringAClientCertificate(), null),
                // TLS 1.2 has no certificate_required (RFC 5246 section 7.4.6).
                Row("handshake_failure", "TLSv1.2", serverRequiringAClientCertificate(), null),
            )
        for (row in rows) {
            val where = "${row.alert} on ${row.version}"
            val client = clientEngineOf(null).apply { enabledProtocols = arrayOf(row.version) }
            row.offers?.let { offer -> client.sslParameters = client.sslParameters.apply { applicationProtocols = arrayOf(offer) } }
            client.beginHandshake()
            val peer = Peer(client)
            val picks = TlsConfig.Default.withApplicationProtocols(row.server.applicationProtocols)
            val server = handlerAgainst(peer, TlsSide.Server(TlsServerContexts.of(row.server)), picks, null)
            assertFailsWith<TransportException>(where) { runBlocking { server.handshake(Duration.INFINITE) } }
            peer.hearsTheEnd()
            assertTrue(row.alert in peer.heard?.message.orEmpty(), "$where: the client heard ${peer.heard?.message}")
            // Nothing is encrypted yet when the hello itself is refused: the record says what it is.
            if (row.alert != "certificate") {
                assertEquals(
                    0x15,
                    peer.wire
                        .last()
                        .first()
                        .toInt(),
                    "$where: the last record is an alert",
                )
            }
        }
    }

    /** An alert that waits at the socket never holds the caller: one who leaves gets away meanwhile. */
    @Test
    fun aCallerWhoLeavesIsNotHeldByAnAlertThatCannotGoOut() =
        runBlocking {
            val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
            val peer = Peer(server)
            val atTheSocket = CompletableDeferred<Unit>()
            var hello = true
            val client =
                handlerAgainst(peer, TlsSide.Client(Host("names.test"), Port(443)), TlsConfig.Default, null) {
                    // The hello and the change_cipher_spec (0x14) go out; what is sealed after them is the alert.
                    if (hello || it.first().toInt() == 0x14) {
                        hello = false
                        peer.takes(it)
                    } else {
                        atTheSocket.complete(Unit)
                        awaitCancellation()
                    }
                }
            var ended: Throwable? = null
            val dial =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    ended = runCatching { client.handshake(3600.seconds) }.exceptionOrNull()
                }
            // Hang guards, not measured waits.
            withTimeout(30.seconds) { atTheSocket.await() }
            dial.cancel()
            withTimeout(30.seconds) { dial.join() }
            // The verdict was there before the caller left: it is still the answer.
            assertIs<TransportFailure.Tls.ServerCertificateRejected>(assertIs<TransportException>(ended).failure)
            Unit
        }

    /**
     * An alert that no peer takes is given up as the handshake's budget ends, at the moment fixed when the handshake began: here 5 seconds
     * from then, 4 of which had passed before the server was refused. The refusal is still the answer.
     */
    @Test
    fun anAlertThatCannotGoOutIsGivenUpAsTheHandshakesBudgetEnds() =
        runBlocking {
            val server = testServerTlsContext().createSSLEngine().apply { useClientMode = false }
            val peer = Peer(server)
            val clock = HandClock()
            var hello = true
            val client =
                handlerAgainst(peer, TlsSide.Client(Host("names.test"), Port(443)), TlsConfig.Default, null, clock) {
                    if (hello || it.first().toInt() == 0x14) {
                        if (hello) clock.advance(4.seconds)
                        hello = false
                        peer.takes(it)
                    } else {
                        awaitCancellation()
                    }
                }
            var ended: Throwable? = null
            val dial = launch(start = CoroutineStart.UNDISPATCHED) { ended = runCatching { client.handshake(5.seconds) }.exceptionOrNull() }
            // Hang guards, not measured waits.
            assertEquals(Nanos(5.seconds.inWholeNanoseconds), withTimeout(30.seconds) { clock.sleeps.receive() })
            clock.advance(1.seconds)
            withTimeout(30.seconds) { dial.join() }
            assertIs<TransportFailure.Tls.ServerCertificateRejected>(assertIs<TransportException>(ended).failure)
            Unit
        }

    /** Trusts no server. */
    private object TrustNone : X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ): Unit = throw CertificateException("no root covers it")

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }
}
