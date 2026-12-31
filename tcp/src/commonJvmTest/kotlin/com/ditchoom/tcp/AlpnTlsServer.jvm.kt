package com.ditchoom.tcp

import com.ditchoom.io.read
import com.ditchoom.tcp.testkit.contract.TlsHalfClose
import com.ditchoom.transport.tls.ApplicationProtocol
import java.net.InetAddress
import java.net.SocketException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import kotlin.concurrent.thread

/** A JSSE [SSLServerSocket]: JSSE answers an offer it shares nothing with by `no_application_protocol`. */
internal actual suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): AlpnTlsServer = JvmAlpnTlsServer(alpn, ends)

private class JvmAlpnTlsServer(
    private val alpn: ServerAlpn,
    private val ends: ServerEnds,
) : AlpnTlsServer {
    private val server =
        testServerTlsContext().serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket

    override val port: Int = server.localPort

    init {
        thread(isDaemon = true, name = "alpn-tls-server") {
            while (true) {
                val peer =
                    try {
                        server.accept() as SSLSocket
                    } catch (_: SocketException) {
                        break
                    }
                thread(isDaemon = true, name = "alpn-tls-peer") { echo(peer) }
            }
        }
    }

    private fun echo(peer: SSLSocket) {
        try {
            peer.use {
                if (alpn is ServerAlpn.Supports) {
                    val params = peer.sslParameters
                    params.applicationProtocols = Array(alpn.protocols.size) { jsseName(ApplicationProtocol(alpn.protocols[it])) }
                    peer.sslParameters = params
                }
                peer.startHandshake()
                val input = peer.inputStream
                val output = peer.outputStream
                val chunk = ByteArray(1024)
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    output.write(chunk, 0, read)
                    output.flush()
                    if (ends == ServerEnds.AfterTheFirstEcho) return
                }
                output.write(TLS_SERVER_TRAILER.encodeToByteArray())
                output.flush()
            }
        } catch (_: Exception) {
            // The client refused, failed or closed; the test asserts on its side.
        }
    }

    override suspend fun close() {
        server.close()
    }
}

/** A server [SSLContext] holding the test certificate ([AlpnTestCertificate]): for JSSE peers in tests; [clientsJudgedBy] judges a client's certificate, else the platform. */
internal fun testServerTlsContext(clientsJudgedBy: Array<TrustManager>? = null): SSLContext {
    val password = "alpn".toCharArray()
    val der =
        Base64.getMimeDecoder().decode(
            AlpnTestCertificate.KEY_PEM
                .lines()
                .filterNot { it.startsWith("-----") }
                .joinToString(""),
        )
    val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
    val certificate = CertificateFactory.getInstance("X.509").generateCertificate(AlpnTestCertificate.CERT_PEM.byteInputStream())
    val keyStore = KeyStore.getInstance("PKCS12").apply { load(null, null) }
    keyStore.setKeyEntry("server", key, password, arrayOf(certificate))
    val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, password) }
    return SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, clientsJudgedBy, null) }
}

internal actual val tlsHalfClose: TlsHalfClose = TlsHalfClose.OnTheWire

internal actual val tlsTruncation: TlsTruncation = TlsTruncation.Reported

internal actual val tlsServerEngine: TlsServerEngine = if (isAndroidRuntime()) TlsServerEngine.BoringSsl else TlsServerEngine.Jsse
