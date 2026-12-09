package com.ditchoom.socket.tcp

import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TlsVersion
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.Untrusted
import com.ditchoom.socket.read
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
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** [TlsReconnectTests] under a system trust the test changes. */
class TlsResumptionTests {
    @Test
    fun aCheckedConnectionResumesToo() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            trusting(AlpnTestCertificate.CERT_PEM) {
                SessionServer("TLSv1.3").use { server ->
                    val seen = List(4) { handshakeWith(server.port, TlsConfig.Default).first }
                    assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Resumed, HandshakeSeen.Resumed), seen)
                }
            }
        }

    @Test
    fun aSessionIsNotResumedOnceTheTrustStoreChanged() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            SessionServer("TLSv1.3").use { server ->
                trusting(AlpnTestCertificate.CERT_PEM) { handshakeWith(server.port, TlsConfig.Default) }
                assertIs<Untrusted>(
                    dialFailure(
                        "127.0.0.1",
                        server.port,
                        TransportConfig.Default.withConnectTimeout(10.seconds).withTls(TlsConfig.Default),
                    ),
                )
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

internal actual suspend fun startSessionTlsServer(
    version: TlsVersion,
    alpn: List<String>,
): SessionTlsServer {
    val server = SessionServer(if (version == TlsVersion.Tls13) "TLSv1.3" else "TLSv1.2", alpn)
    return object : SessionTlsServer {
        override val port: Int = server.port
        override val otherPort: Int = server.listen()

        override suspend fun close() = server.close()
    }
}

internal actual fun reconnectsOver(version: TlsVersion): Reconnects = Reconnects.Resumed

/** A JSSE server on `127.0.0.1` speaking [protocol] that tells its sessions apart by when they were made, which resuming keeps. */
internal class SessionServer(
    private val protocol: String,
    private val alpn: List<String> = emptyList(),
) : AutoCloseable {
    private val made: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val context: SSLContext = testServerTlsContext()
    private val listeners = ArrayList<SSLServerSocket>()
    val port: Int = listen()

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
                awaitNewMillisecond()
                peer.startHandshake()
                val saw = if (made.add(peer.session.creationTime)) HandshakeSeen.Full else HandshakeSeen.Resumed
                val chunk = ByteArray(1024)
                while (peer.inputStream.read(chunk) >= 0) peer.outputStream.write(saw.name.encodeToByteArray())
            }
        } catch (_: Exception) {
            // The client refused, failed or closed; the test asserts on its side.
        }
    }

    /** Creation times are in milliseconds: a session made after this has one that no session before it has. */
    private fun awaitNewMillisecond() {
        val from = System.currentTimeMillis()
        while (System.currentTimeMillis() == from) Thread.yield()
    }

    override fun close() = listeners.forEach { it.close() }
}
