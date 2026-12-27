@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.io.Clocks
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.linkEnd
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * An engine may call a TLS 1.2 handshake done before the server's Finished came (RFC 7918). Its proof is `PeerProof.WithFirstData` until
 * data opens, and an alert is weighed by that.
 */
class TlsAlertBeforeFirstDataTests {
    /** A server in memory that answers the client's last flight with a plain alert. */
    private class Server(
        private val engine: SSLEngine,
        private val alert: Int,
    ) {
        private val unread = ByteBuffer.allocate(1 shl 16).apply { limit(0) }
        private val sink = ByteBuffer.allocate(1 shl 15)
        private var flights = 0

        fun takes(bytes: ByteArray) {
            unread.compact().put(bytes).flip()
        }

        fun flight(): ByteArray {
            if (flights++ > 0) return byteArrayOf(0x15, 3, 3, 0, 2, 2, alert.toByte())
            val out = ByteBuffer.allocate(1 shl 16)
            while (true) {
                when (engine.handshakeStatus) {
                    HandshakeStatus.NEED_TASK -> (engine.delegatedTask ?: error("a task was asked for")).run()
                    HandshakeStatus.NEED_WRAP -> engine.wrap(ByteBuffer.allocate(0), out)
                    else -> if (!unread.hasRemaining() || engine.unwrap(unread, sink).bytesConsumed() == 0) break
                }
            }
            return ByteArray(out.position()).also { out.flip().get(it) }
        }
    }

    /** [engine] as one that calls its handshake done once its own last flight left, before the server's came (RFC 7918). */
    private class DoneEarly(
        private val engine: SSLEngine,
    ) : NoRepeatEngine(engine) {
        private var flights = 0

        override fun getHandshakeStatus(): HandshakeStatus {
            val now = engine.handshakeStatus
            return if (flights > 1 && now == HandshakeStatus.NEED_UNWRAP) HandshakeStatus.NOT_HANDSHAKING else now
        }

        /** What was settled so far, as such an engine tells it. */
        override fun getSession(): SSLSession = engine.handshakeSession ?: engine.session

        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ): SSLEngineResult {
            val waited = engine.handshakeStatus
            return super.wrap(srcs, offset, length, dst).also {
                if (waited == HandshakeStatus.NEED_WRAP &&
                    it.bytesProduced() > 0
                ) {
                    flights++
                }
            }
        }
    }

    private fun conscryptEngine(): SSLEngine =
        SSLContext
            .getInstance("TLS", Conscrypt.newProvider())
            .apply { init(null, arrayOf(TrustAll), null) }
            .createSSLEngine("localhost", 443)
            .apply {
                useClientMode = true
                enabledProtocols = arrayOf("TLSv1.2")
                Conscrypt.setApplicationProtocols(this, arrayOf("h2"))
            }

    /** Our client, with [engine], against a server whose last flight is alert 42: what the dial or the first read ends with. */
    private fun answeredWithAnAlert(engine: SSLEngine): TransportException {
        val serverEngine =
            testServerTlsContext().createSSLEngine().apply {
                useClientMode = false
                enabledProtocols = arrayOf("TLSv1.2")
                sslParameters = sslParameters.apply { applicationProtocols = arrayOf("h2") }
            }
        val server = Server(serverEngine, 42)
        val factory = BufferFactory.managed()
        val client =
            JvmTlsHandler(
                config = TlsConfig.Default,
                side = TlsSide.Client(Host("localhost"), Port(443)),
                rawRead = { room, _ -> server.flight().also { room.room().byteBuffer.put(it) }.size },
                rawWrite = { from, _ ->
                    val bytes = ByteArray(from.byteBuffer.remaining()).also { from.byteBuffer.get(it) }
                    server.takes(bytes)
                    bytes.size
                },
                bufferFactory = factory,
                plaintexts = plaintextsOf(factory),
                ciphertextBytes = 1 shl 16,
                engineFor = { engine },
                answerWithin = 10.seconds,
                clock = Clocks.System.monotonic,
            )
        return assertFailsWith<TransportException> {
            runBlocking {
                client.handshake(10.seconds)
                client.unwrap(10.seconds)
            }
        }
    }

    @Test
    fun anAlertBeforeTheFirstDataIsATransientLoss() {
        val thrown = answeredWithAnAlert(DoneEarly(conscryptEngine()))
        assertEquals(TlsIoPhase.Read, assertIs<TlsFault.RefusedByPeer>(thrown.failure).phase, "the handshake was called done")
        assertEquals<Retry>(Retry.Soon, assertIs<End.Lost>(linkEnd(thrown)).kind.retry, "$thrown")
    }

    /** Conscrypt as the tests have it waits for the server's Finished, so the same alert is the handshake's. A build that does not is the case above. */
    @Test
    fun conscryptWaitsForTheServersFinished() {
        val thrown = answeredWithAnAlert(conscryptEngine())
        assertEquals(TlsIoPhase.Handshake, assertIs<TlsFault.RefusedByPeer>(thrown.failure).phase)
    }
}
