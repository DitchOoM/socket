package com.ditchoom.tcp

import kotlinx.coroutines.CompletableDeferred

private val tls: dynamic = js("require('tls')")

/** Node's `tls.createServer`: an offer it shares nothing with gets `no_application_protocol`. */
internal actual suspend fun startAlpnTlsServer(
    alpn: ServerAlpn,
    ends: ServerEnds,
): AlpnTlsServer {
    val options: dynamic = js("({})")
    options.key = AlpnTestCertificate.KEY_PEM
    options.cert = AlpnTestCertificate.CERT_PEM
    if (alpn is ServerAlpn.Supports) options.ALPNProtocols = alpn.protocols.toTypedArray()
    options.allowHalfOpen = true
    val server: dynamic =
        tls.createServer(options) { peer: dynamic ->
            peer.on("error") { _: dynamic -> }
            when (ends) {
                ServerEnds.AfterTheClient -> {
                    peer.on("data") { chunk: dynamic -> peer.write(chunk) }
                    peer.on("end") { peer.end(TLS_SERVER_TRAILER) }
                }
                ServerEnds.AfterTheFirstEcho -> peer.once("data") { chunk: dynamic -> peer.end(chunk) }
            }
        }
    // A refused or failed handshake is the client's to assert on.
    server.on("tlsClientError") { _: dynamic -> }
    // Half-open, one whose client left mid-handshake never closes by itself, and the server's close waits for it.
    val connections = ArrayList<dynamic>()
    server.on("connection") { connection: dynamic -> connections.add(connection) }
    val listening = CompletableDeferred<Unit>()
    server.once("error") { e: dynamic -> listening.completeExceptionally(IllegalStateException("listen failed: ${e.message}")) }
    server.listen(0, "127.0.0.1") { listening.complete(Unit) }
    listening.await()
    val port = (server.address().port as Number).toInt()
    return object : AlpnTlsServer {
        override val port: Int = port

        override suspend fun close() {
            val closed = CompletableDeferred<Unit>()
            server.close { closed.complete(Unit) }
            connections.forEach { it.destroy() }
            closed.await()
        }
    }
}

internal actual val tlsWriteShutdown: WriteShutdown = WriteShutdown.Sent

internal actual val tlsTruncation: TlsTruncation = TlsTruncation.LooksLikeAnEnd

internal actual val identitiesArePkcs12Only: Boolean = false

/** Whether closing a server ends the connections it accepted: Node destroys them with the server, every other platform keeps them. */
internal actual val serverCloseEndsAccepted: Boolean = true
