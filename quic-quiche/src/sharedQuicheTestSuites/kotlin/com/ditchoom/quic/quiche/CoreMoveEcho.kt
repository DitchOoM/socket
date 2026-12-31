package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.core.edge.CoreClient
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.read
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/** What one stream echoed before a move of its connection, what the move came to, and what the stream echoed after. */
internal class MoveEcho(
    val before: String,
    val outcome: MoveOutcome,
    val after: String,
)

/**
 * Connects to the echo server at [host]:[port], echoes `before` on a stream, moves the connection toward the address
 * [bind] names for it ([moveOnce]), and echoes `after` on the same stream: an active migration (RFC 9000 §9) the stream
 * outlives.
 */
internal suspend fun echoAcrossAMove(
    host: String,
    port: Int,
    options: QuicClientOptions,
    bind: (CoreClient) -> PeerKey,
): MoveEcho {
    val client = connectCoreClient(host, port, "localhost", options, CONNECT)
    return client.connection.public().asBlock { connection ->
        connection
            .openStream {
                val before = echoOnce(connection, send, receive, "before")
                val outcome = moveOnce(client, bind(client))
                MoveEcho(before, outcome, echoOnce(connection, send, receive, "after"))
            }.getOrElse { throw AssertionError("no stream: $it") }
    }
}

/** An echo server ([echoConnection]) on [host] for [block], which is handed its port. */
internal suspend fun <R> withEchoListener(
    host: String,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    block: suspend (Int) -> R,
): R =
    serveQuicOnCore(BindTo.at(IpAddress(host), LocalPort.Ephemeral), tls, options, memory = leakedMemory()) { listener ->
        coroutineScope {
            val serving = launch { listener.serve { echoConnection(this) } }
            try {
                block(listener.port.number)
            } finally {
                serving.cancel()
            }
        }
    }.getOrElse { throw AssertionError("not serving: $it") }

/** Writes [text] and reads until as many bytes came back; answers what came back. */
private suspend fun echoOnce(
    connection: QuicConnection,
    send: QuicSendStream,
    receive: QuicReceiveStream,
    text: String,
): String {
    val out = connection.bufferFactory.allocate(text.length.bytes)
    try {
        out.writeText(text, Utf8.Strict)
        out.resetForRead()
        val written = send.seam.write(out)
        if (written != StreamWrite.Written) throw AssertionError("'$text' was not written: $written")
    } finally {
        out.freeNativeMemory()
    }
    val echoed = StringBuilder()
    withTimeout(ECHO) {
        while (echoed.length < text.length) {
            receive
                .seam
                .read { echoed.append(it.readText(it.remaining())) }
                .getOrElse { throw AssertionError("the echo of '$text' ended $it after '$echoed'") }
        }
    }
    return echoed.toString()
}

private val CONNECT = 10.seconds
private val ECHO = 5.seconds
