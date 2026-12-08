package com.ditchoom.socket

import com.ditchoom.data.readString
import com.ditchoom.data.writeString
import java.io.File
import java.net.InetAddress
import java.net.SocketException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Reconnecting to a TLS server resumes the session, and only under the trust the session was made under. The evidence is
 * the server's: [SessionServer] counts the sessions its connections had, and a resumed connection's is an earlier one.
 */
class TlsResumptionTests {
    @Test
    fun reconnectingResumesTheSessionOnTls13() = reconnectingResumes("TLSv1.3")

    @Test
    fun reconnectingResumesTheSessionOnTls12() = reconnectingResumes("TLSv1.2")

    private fun reconnectingResumes(protocol: String) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            SessionServer(protocol).use { server ->
                repeat(4) { echo(server, TlsConfig.Insecure) }
                assertEquals(1, server.sessions, "TLS sessions made in 4 connects over $protocol")
            }
        }

    @Test
    fun aCheckedConnectionResumesToo() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            trusting(AlpnTestCertificate.CERT_PEM) {
                SessionServer("TLSv1.3").use { server ->
                    repeat(4) { echo(server, TlsConfig.Default) }
                    assertEquals(1, server.sessions)
                }
            }
        }

    /** The protocols offered are no part of a session: a resumed connection negotiates its own (RFC 8446 section 4.2.10 ties them to 0-RTT only). */
    @Test
    fun aResumedConnectionNegotiatesItsOwnProtocol() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            SessionServer("TLSv1.3", listOf("h2", "http/1.1")).use { server ->
                val picked =
                    listOf(ApplicationProtocol.H2, ApplicationProtocol.Http11).map {
                        echo(server, TlsConfig.Insecure.withApplicationProtocols(listOf(it)))
                    }
                assertEquals<List<ProtocolNegotiation>>(
                    listOf(ApplicationProtocol.H2, ApplicationProtocol.Http11).map { ProtocolNegotiation.Agreed(it) },
                    picked,
                )
                assertEquals(1, server.sessions)
            }
        }

    @Test
    fun aSessionMadeWithoutCheckingTheServerIsNotResumedByAConnectionThatChecksIt() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            SessionServer("TLSv1.3").use { server ->
                echo(server, TlsConfig.Insecure)
                assertFailsWith<ServerCertificateRejectedException> { echo(server, TlsConfig.Default) }
            }
        }

    @Test
    fun aSessionIsNotResumedOnceTheTrustStoreChanged() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            SessionServer("TLSv1.3").use { server ->
                trusting(AlpnTestCertificate.CERT_PEM) { echo(server, TlsConfig.Default) }
                assertFailsWith<ServerCertificateRejectedException> { echo(server, TlsConfig.Default) }
            }
        }

    @Test
    fun aSessionIsNotOfferedToAnotherPort() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            // One server context behind two ports: it would resume either's ticket, so only the client keeps them apart.
            SessionServer("TLSv1.3").use { server ->
                val other = server.listen()
                echo(server, TlsConfig.Insecure)
                echo(server, TlsConfig.Insecure, other)
                assertEquals(2, server.sessions)
            }
        }

    private suspend fun echo(
        server: SessionServer,
        config: TlsConfig,
        port: Int = server.port,
    ): ProtocolNegotiation {
        server.awaitNewMillisecond()
        return ClientSocket.connectTls(port, "127.0.0.1", config, TransportConfig(connectTimeout = 10.seconds)) { socket ->
            socket.writeString("hi")
            // The server's tickets come before its first byte, so this read has taken them in.
            assertTrue(socket.readString(deadline = 10.seconds).startsWith("hi"))
            socket.handshake.applicationProtocol
        }
    }

    private suspend fun trusting(
        pem: String,
        block: suspend () -> Unit,
    ) {
        val file = File.createTempFile("resumption-trust", ".p12")
        val keys = listOf("javax.net.ssl.trustStore" to file.path, "javax.net.ssl.trustStorePassword" to "changeit")
        val before = keys.map { (key, _) -> key to System.getProperty(key) }
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setCertificateEntry("test", CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()))
        file.outputStream().use { store.store(it, "changeit".toCharArray()) }
        keys.forEach { (key, value) -> System.setProperty(key, value) }
        try {
            block()
        } finally {
            before.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
            file.delete()
        }
    }
}

/** A JSSE echo server on `127.0.0.1` speaking [protocol] that counts its TLS sessions by when they were made, which resuming keeps. */
internal class SessionServer(
    private val protocol: String,
    private val alpn: List<String> = emptyList(),
) : AutoCloseable {
    private val made: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val context: SSLContext = testServerTlsContext()
    private val listeners = ArrayList<SSLServerSocket>()
    val sessions: Int get() = made.size
    val port: Int = listen()

    /** Creation times are in milliseconds: a session made after this has one that no session before it has. */
    fun awaitNewMillisecond() {
        val from = System.currentTimeMillis()
        while (System.currentTimeMillis() == from) Thread.yield()
    }

    fun listen(): Int {
        val listener = context.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        listener.enabledProtocols = arrayOf(protocol)
        listeners += listener
        thread(isDaemon = true, name = "session-tls-server") {
            while (true) {
                val peer =
                    try {
                        listener.accept() as SSLSocket
                    } catch (_: SocketException) {
                        break
                    }
                thread(isDaemon = true, name = "session-tls-peer") { serve(peer) }
            }
        }
        return listener.localPort
    }

    private fun serve(peer: SSLSocket) {
        try {
            peer.use {
                if (alpn.isNotEmpty()) peer.sslParameters = peer.sslParameters.apply { applicationProtocols = alpn.toTypedArray() }
                peer.startHandshake()
                made += peer.session.creationTime
                val chunk = ByteArray(1024)
                while (true) {
                    val read = peer.inputStream.read(chunk)
                    if (read < 0) break
                    peer.outputStream.write(chunk, 0, read)
                }
            }
        } catch (_: Exception) {
            // The client refused, failed or closed; the test asserts on its side.
        }
    }

    override fun close() = listeners.forEach { it.close() }
}
