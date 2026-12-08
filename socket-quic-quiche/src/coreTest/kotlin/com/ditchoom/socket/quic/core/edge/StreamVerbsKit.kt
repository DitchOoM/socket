package com.ditchoom.socket.quic.core.edge

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.socket.bytesOf
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamLimit
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.read
import com.ditchoom.socket.send
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Both ends of a loopback connection. */
internal class BothEnds(
    val client: QuicConnection,
    val server: QuicConnection,
    private val arrivals: Channel<QuicStream>,
) {
    /** A stream at the client's end and at the server's, opened by a byte the server took. */
    suspend fun stream(): Pair<QuicStream, QuicStream> {
        val near = client.openStream().getOrElse { throw AssertionError("not opened: $it") }
        near.send.send(bytesOf("!")).fold({ }, { throw AssertionError("not sent: $it") })
        val far = arrivals.receive()
        far.receive.read { it.readByte() }.fold({ }, { throw AssertionError("no byte: $it") })
        return near to far
    }
}

private val MANY_STREAMS = coreTestOptions.copy(incomingStreams = IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000u)))

/** Connects and runs [body] on both ends; a server's stream stays open until [body] returns. */
internal fun bothEnds(
    limit: Duration = 30.seconds,
    body: suspend CoroutineScope.(BothEnds) -> Unit,
) = recordedBlocking {
    val arrivals = Channel<QuicStream>(Channel.UNLIMITED)
    val over = CompletableDeferred<Unit>()
    val served = CompletableDeferred<QuicConnection>()
    withCoreServer(options = MANY_STREAMS, onConnection = { core ->
        val connection = core.public()
        served.complete(connection)
        connection.handleStreams { incoming ->
            arrivals.send(incoming as QuicStream)
            over.await()
        }
    }) { server ->
        val client = connectCore(server.port).connection.public()
        try {
            withTimeout(limit) { body(BothEnds(client, served.await(), arrivals)) }
        } finally {
            over.complete(Unit)
            client.close()
        }
    }
}

/** What it failed with. */
internal fun Outcome<*>.failed(): Failure = fold({ throw AssertionError("succeeded: $it") }, { it })
