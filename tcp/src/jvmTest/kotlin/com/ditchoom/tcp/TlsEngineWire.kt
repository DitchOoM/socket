package com.ditchoom.tcp

import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.X509TrustManager

// Two JSSE/Conscrypt engines joined in memory, for the tests of TlsRecords (the record layer under a TLS socket).

/** [text] sealed by [server] as one record. */
internal fun seal(
    server: SSLEngine,
    text: String,
): ByteArray {
    val out = ByteBuffer.allocate(server.session.packetBufferSize)
    server.wrap(ByteBuffer.wrap(text.toByteArray()), out)
    out.flip()
    return ByteArray(out.remaining()).also { out.get(it) }
}

internal fun handshakeEngines(
    client: SSLEngine,
    server: SSLEngine,
) {
    client.beginHandshake()
    server.beginHandshake()
    val toServer = ByteBuffer.allocate(1 shl 17)
    val toClient = ByteBuffer.allocate(1 shl 17)
    val sink = ByteBuffer.allocate(1 shl 17)

    fun open(
        engine: SSLEngine,
        inbound: ByteBuffer,
    ): Boolean {
        inbound.flip()
        val consumed = engine.unwrap(inbound, sink).bytesConsumed()
        inbound.compact()
        return consumed > 0
    }

    fun step(
        engine: SSLEngine,
        inbound: ByteBuffer,
        outbound: ByteBuffer,
    ) {
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_TASK -> while (true) engine.delegatedTask?.run() ?: break
                HandshakeStatus.NEED_WRAP -> engine.wrap(ByteBuffer.allocate(0), outbound)
                HandshakeStatus.NOT_HANDSHAKING -> return
                else -> if (!open(engine, inbound)) return
            }
        }
    }
    var rounds = 0
    while (client.handshakeStatus != HandshakeStatus.NOT_HANDSHAKING || server.handshakeStatus != HandshakeStatus.NOT_HANDSHAKING) {
        step(client, toClient, toServer)
        step(server, toServer, toClient)
        check(++rounds < 20) { "no handshake: client ${client.handshakeStatus}, server ${server.handshakeStatus}" }
    }
    // The server's tickets.
    while (toClient.position() > 0 && open(client, toClient)) Unit
}

internal object TrustAll : X509TrustManager {
    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
    ) = Unit

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
    ) = Unit

    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}
