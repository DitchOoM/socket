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

/** Joins [client] and [server] to an open connection, the client having read all of it, the server's tickets too. */
internal fun handshakeEngines(
    client: SSLEngine,
    server: SSLEngine,
) {
    val tickets = ByteBuffer.wrap(handshakeKeepingTickets(client, server))
    val sink = ByteBuffer.allocate(1 shl 17)
    while (tickets.hasRemaining()) check(client.unwrap(tickets, sink).bytesConsumed() > 0) { "a ticket the client did not take" }
}

/** Joins [client] and [server]; what the server sent after the client was done (its session tickets) is returned, not yet read. */
internal fun handshakeKeepingTickets(
    client: SSLEngine,
    server: SSLEngine,
): ByteArray {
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
    while (true) if (server.wrap(ByteBuffer.allocate(0), toClient).bytesProduced() == 0) break
    toClient.flip()
    return ByteArray(toClient.remaining()).also { toClient.get(it) }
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
