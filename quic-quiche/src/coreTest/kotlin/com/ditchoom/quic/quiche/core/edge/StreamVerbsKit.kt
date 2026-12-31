package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.bytesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Both ends of a loopback connection. */
internal class BothEnds(
    val client: QuicConnection,
    val server: QuicConnection,
    private val arrivals: Arrivals,
) {
    /**
     * A stream at the client's end and at the server's, opened by a byte the server took. The server's end is the one
     * with the client's stream id: callers open streams concurrently, and arrival order is not open order.
     */
    suspend fun stream(): Pair<QuicStream, QuicStream> {
        val near = opened()
        return near to farEndOf(near)
    }

    /** A client stream, opened by a byte sent on it. */
    suspend fun opened(): QuicStream {
        val near = client.open().getOrElse { throw AssertionError("not opened: $it") }
        near.send.write(bytesOf("!")).fold({ }, { throw AssertionError("not sent: $it") })
        return near
    }

    /** The server's end of [near], its opening byte taken. */
    suspend fun farEndOf(near: QuicStream): QuicStream {
        val far = arrivals.of(near.id)
        far.receive.read { readByte() }.fold({ }, { throw AssertionError("no byte: $it") })
        return far
    }
}

/** The server's streams by id, each awaited by the client end that opened it. */
internal class Arrivals {
    private val lock = Mutex()
    private val slots = mutableMapOf<QuicStreamId, CompletableDeferred<QuicStream>>()

    private suspend fun slot(id: QuicStreamId) = lock.withLock { slots.getOrPut(id) { CompletableDeferred() } }

    suspend fun arrived(stream: QuicStream) {
        slot(stream.id).complete(stream)
    }

    suspend fun of(id: QuicStreamId): QuicStream = slot(id).await()
}

private val MANY_STREAMS = coreTestOptions.withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1_000u)))

/** Connects and runs [body] on both ends; a server's stream stays open until [body] returns. */
internal fun bothEnds(
    limit: Duration = 30.seconds,
    maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    body: suspend CoroutineScope.(BothEnds) -> Unit,
) = recordedBlocking {
    val arrivals = Arrivals()
    val over = CompletableDeferred<Unit>()
    val served = CompletableDeferred<QuicConnection>()
    withCoreServer(realClock, options = MANY_STREAMS.forServer(), onConnection = { core ->
        val connection = core.public()
        served.complete(connection)
        connection.acceptEachStream {
            arrivals.arrived(this as QuicStream)
            over.await()
        }
    }) { server ->
        val client = connectCore(realClock, server.port, maxFrameBytes = maxFrameBytes, loops = realClock.loops).connection.public()
        try {
            withTimeout(limit) { body(BothEnds(client, served.await(), arrivals)) }
        } finally {
            over.complete(Unit)
            client.close()
            // The accepted connection is the application's: closing it gives back the stream bytes it still holds.
            if (served.isCompleted) served.await().close()
        }
    }
}

/** What it failed with. */
internal fun Outcome<*, *>.failed(): Failure = fold({ throw AssertionError("succeeded: $it") }, { it })
