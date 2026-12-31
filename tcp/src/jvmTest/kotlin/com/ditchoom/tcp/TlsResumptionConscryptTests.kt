@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Clocks
import com.ditchoom.io.read
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** [TlsReconnectTests] through Android's TLS engine. On the JVM alone: elsewhere Conscrypt is the platform's own. */
class TlsResumptionConscryptTests {
    @Test
    fun reconnectingResumesTheSessionOnTls13() = reconnectingResumes("TLSv1.3")

    @Test
    fun reconnectingResumesTheSessionOnTls12() = reconnectingResumes("TLSv1.2")

    /** Resuming skips the certificate: a session made without the name check is no use to a connection that checks it. */
    @Test
    fun aSessionMadeWithoutTheNameCheckIsNotResumedByOneThatChecksIt() =
        runBlocking {
            val contexts = TlsClientContexts(Clocks.System.wall) { SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()) }
            val chainOnly =
                TlsConfig.Default.withCertificateCheck(
                    CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped),
                )
            trusting(AlpnTestCertificate.CERT_PEM) {
                SessionServer("TLSv1.3").use { server ->
                    fun connect() = SocketChannel.open(InetSocketAddress("127.0.0.1", server.port))
                    assertEquals("Full", connect().use { say(it, server.port, contexts, chainOnly, "other.test") })
                    assertFailsWithFailure<TransportFailure.Tls> {
                        connect().use {
                            say(
                                it,
                                server.port,
                                contexts,
                                TlsConfig.Default,
                                "other.test",
                            )
                        }
                    }
                }
            }
        }

    /**
     * A resumed session asks no trust manager, so what holds it to the name is the check after the handshake. One context for both trusts, as a
     * provider that shares its sessions would have, lets the session made without the name check come to a connection that asks for it.
     */
    @Test
    fun aSessionThatIsResumedIsHeldToTheNameToo() =
        runBlocking {
            for (protocol in listOf("TLSv1.3", "TLSv1.2")) {
                val one = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider())
                val contexts = TlsClientContexts(Clocks.System.wall) { one }
                val chainOnly =
                    TlsConfig.Default.withCertificateCheck(
                        CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped),
                    )
                trusting(AlpnTestCertificate.CERT_PEM) {
                    SessionServer(protocol).use { server ->
                        fun connect() = SocketChannel.open(InetSocketAddress("127.0.0.1", server.port))
                        val seen = List(2) { connect().use { say(it, server.port, contexts, chainOnly, "other.test") } }
                        assertEquals(listOf("Full", "Resumed"), seen, protocol)
                        val sent = AtomicInteger()
                        val refused =
                            assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> {
                                connect().use { say(it, server.port, contexts, TlsConfig.Default, "other.test", sent) }
                            }
                        val rejection = refused.rejection as PeerCertificateRejection.ChainNotVerified
                        assertEquals(ChainFault.NameMismatch, rejection.verdict.fault, protocol)
                        assertEquals("other.test", rejection.serverName, protocol)
                        assertTrue(sent.get() <= MOST_WRITES, "the hello, our finish and the goodbye, not ${sent.get()} writes")
                    }
                }
            }
        }

    private fun reconnectingResumes(protocol: String) =
        runBlocking {
            val contexts = TlsClientContexts(Clocks.System.wall) { SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()) }
            SessionServer(protocol).use { server ->
                val seen =
                    List(4) { SocketChannel.open(InetSocketAddress("127.0.0.1", server.port)).use { say(it, server.port, contexts) } }
                assertEquals(listOf("Full", "Resumed", "Resumed", "Resumed"), seen, protocol)
            }
        }

    private suspend fun say(
        channel: SocketChannel,
        port: Int,
        contexts: TlsClientContexts,
        config: TlsConfig = TlsConfig.Insecure,
        hostname: String = "127.0.0.1",
        sent: AtomicInteger = AtomicInteger(),
    ): String {
        val client =
            JvmTlsHandler(
                config = config,
                side = TlsSide.Client(Host(hostname), Port(port)),
                rawRead = { room, _ -> channel.read(room.room().byteBuffer) },
                rawWrite = { buffer, _ -> channel.write(buffer.byteBuffer).also { sent.incrementAndGet() } },
                contexts = contexts,
                clock = Clocks.System.monotonic,
                answerWithin = Duration.INFINITE,
            )
        client.handshake(10.seconds)
        val hi = BufferFactory.Default.allocate(2.bytes)
        hi.writeText("hi")
        hi.resetForRead()
        client.wrap(hi.unwrapFully() as BaseJvmBuffer, 10.seconds)
        return client.unwrap(10.seconds).let { reply -> reply.readText(reply.remaining()).also { client.giveBack(reply) } }
    }

    private companion object {
        const val MOST_WRITES = 6
    }
}
