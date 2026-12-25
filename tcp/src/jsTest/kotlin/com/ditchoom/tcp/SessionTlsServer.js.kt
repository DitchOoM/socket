package com.ditchoom.tcp

import com.ditchoom.transport.tls.TlsVersion
import kotlinx.coroutines.CompletableDeferred

/** One Node TLS server fed by two listeners. */
internal actual suspend fun startSessionTlsServer(
    version: TlsVersion,
    alpn: List<String>,
): SessionTlsServer {
    val options: dynamic = js("({})")
    options.key = AlpnTestCertificate.KEY_PEM
    options.cert = AlpnTestCertificate.CERT_PEM
    options.minVersion = if (version == TlsVersion.Tls13) "TLSv1.3" else "TLSv1.2"
    options.maxVersion = options.minVersion
    if (alpn.isNotEmpty()) options.ALPNProtocols = alpn.toTypedArray()
    val server: dynamic =
        js("require('tls')").createServer(options) { peer: dynamic ->
            peer.on("error") { _: dynamic -> }
            peer.once("data") { _: dynamic -> peer.write((if (peer.isSessionReused()) HandshakeSeen.Resumed else HandshakeSeen.Full).name) }
        }
    server.on("tlsClientError") { _: dynamic -> }
    val connections = ArrayList<dynamic>()

    suspend fun listen(): dynamic {
        val listener: dynamic =
            js("require('net')").createServer { connection: dynamic ->
                connections.add(connection)
                connection.on("error") { _: dynamic -> }
                server.emit("connection", connection)
            }
        val listening = CompletableDeferred<Unit>()
        listener.once("error") { e: dynamic -> listening.completeExceptionally(IllegalStateException("listen failed: ${e.message}")) }
        listener.listen(0, "127.0.0.1") { listening.complete(Unit) }
        listening.await()
        return listener
    }
    val listeners = listOf(listen(), listen())
    return object : SessionTlsServer {
        override val port: Int = (listeners[0].address().port as Number).toInt()
        override val otherPort: Int = (listeners[1].address().port as Number).toInt()

        override suspend fun close() {
            listeners.forEach { it.close() }
            connections.forEach { it.destroy() }
        }
    }
}

internal actual fun reconnectsOver(version: TlsVersion): Reconnects = Reconnects.Resumed

/** Node's `tls` checks the certificate against the name as given. */
internal actual fun underscoreNameCheckedBy(): UnderscoreName = UnderscoreName.CheckedAsAnyOther
