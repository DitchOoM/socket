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
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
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
            val contexts = TlsClientContexts { SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()) }
            val chainOnly = TlsConfig.Default.withCertificateCheck(CertificateCheck.Required(HostnameCheck.Skipped))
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

    private fun reconnectingResumes(protocol: String) =
        runBlocking {
            val contexts = TlsClientContexts { SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()) }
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
    ): String {
        val client =
            JvmTlsHandler(
                config = config,
                side = TlsSide.Client(Host(hostname), Port(port)),
                rawRead = { room, _ -> channel.read(room.room().byteBuffer) },
                rawWrite = { buffer, _ -> channel.write(buffer.byteBuffer) },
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
}
