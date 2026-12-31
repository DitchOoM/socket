package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

internal actual suspend fun startAskingTlsServer(version: TlsVersion): AskingTlsServer {
    val options: dynamic = js("({})")
    options.key = AlpnTestCertificate.KEY_PEM
    options.cert = AlpnTestCertificate.CERT_PEM
    options.minVersion = if (version == TlsVersion.Tls13) "TLSv1.3" else "TLSv1.2"
    options.maxVersion = options.minVersion
    options.requestCert = true
    options.rejectUnauthorized = false
    val ended = Channel<ClientCertificateSeen>(Channel.UNLIMITED)
    // By the client's port, which a connection and the TLS socket Node makes over it both have.
    val presented = HashSet<Int>()
    val server: dynamic =
        js("require('tls')").createServer(options) { peer: dynamic ->
            if (peer.getPeerCertificate().subject != undefined) presented.add((peer.remotePort as Number).toInt())
            peer.on("error") { _: dynamic -> }
            peer.once("data") { _: dynamic -> peer.write(HandshakeSeen.Full.name) }
        }
    server.on("tlsClientError") { _: dynamic -> }
    val connections = ArrayList<dynamic>()
    server.on("connection") { connection: dynamic ->
        connections.add(connection)
        val port = (connection.remotePort as Number).toInt()
        connection.on("close") { _: dynamic ->
            ended.trySend(if (presented.remove(port)) ClientCertificateSeen.Presented else ClientCertificateSeen.None)
        }
    }
    val listening = CompletableDeferred<Unit>()
    server.once("error") { e: dynamic -> listening.completeExceptionally(IllegalStateException("listen failed: ${e.message}")) }
    server.listen(0, "127.0.0.1") { listening.complete(Unit) }
    listening.await()
    return object : AskingTlsServer {
        override val port: Int = (server.address().port as Number).toInt()

        override suspend fun nextEnded(): ClientCertificateSeen = ended.receive()

        override suspend fun close() {
            server.close()
            connections.forEach { it.destroy() }
        }
    }
}

internal actual val clientCertificateOver: ClientCertificateOver = ClientCertificateOver.Tls13Only
