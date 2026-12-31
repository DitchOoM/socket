package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion
import kotlinx.coroutines.channels.Channel
import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

internal actual suspend fun startAskingTlsServer(version: TlsVersion): AskingTlsServer = JsseAskingServer(version)

internal actual val clientCertificateOver: ClientCertificateOver = ClientCertificateOver.Tls12AndTls13

/** One connection at a time: [JsseAskingServer.TakesAny] is asked about the one being served. */
private class JsseAskingServer(
    version: TlsVersion,
) : AskingTlsServer {
    /** Told of a client's certificate as soon as its message arrived, whether the handshake ends well or not. */
    private class TakesAny : X509TrustManager {
        @Volatile
        var seen = ClientCertificateSeen.None

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) {
            seen = ClientCertificateSeen.Presented
        }

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>,
            authType: String,
        ) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val clients = TakesAny()
    private val ended = Channel<ClientCertificateSeen>(Channel.UNLIMITED)
    private val listener =
        testServerTlsContext(arrayOf(clients))
            .serverSocketFactory
            .createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket

    override val port: Int = listener.localPort

    init {
        listener.enabledProtocols = arrayOf(if (version == TlsVersion.Tls13) "TLSv1.3" else "TLSv1.2")
        listener.wantClientAuth = true
        thread(isDaemon = true, name = "asking-tls-server") {
            while (true) {
                val peer =
                    try {
                        listener.accept() as SSLSocket
                    } catch (_: SocketException) {
                        break
                    }
                clients.seen = ClientCertificateSeen.None
                serve(peer)
                ended.trySend(clients.seen)
            }
        }
    }

    private fun serve(peer: SSLSocket) {
        try {
            peer.use {
                val chunk = ByteArray(1024)
                while (peer.inputStream.read(chunk) >= 0) peer.outputStream.write(HandshakeSeen.Full.name.encodeToByteArray())
            }
        } catch (_: IOException) {
            // The client refused, failed or closed; the test asserts on its side.
        }
    }

    override suspend fun nextEnded(): ClientCertificateSeen = ended.receive()

    override suspend fun close() = listener.close()
}
