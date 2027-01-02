@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.HalfCloseNotOnTheWire
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** `closeWrite` ends our direction after every byte written: a peer that reads our end has read all of a message, never a part of one. */
class CloseWriteAfterWaitingWritesTests {
    @Test
    fun aCloseWriteBehindAWriteThatStillWaitsComesAfterAllOfIt() = withPair { writer, reader -> waitsBehindTheWrite(writer, reader) }

    @Test
    fun aCloseWriteAfterACancelledWriteNeverEndsHalfAMessage() = withPair { writer, reader -> neverEndsHalfAMessage(writer, reader) }

    /** The same under TLS, where the goodbye goes before the FIN. */
    @Test
    fun aTlsCloseWriteBehindAWriteThatStillWaitsComesAfterAllOfIt() = withTlsPair { writer, reader -> waitsBehindTheWrite(writer, reader) }

    @Test
    fun aTlsCloseWriteAfterACancelledWriteNeverEndsHalfAMessage() = withTlsPair { writer, reader -> neverEndsHalfAMessage(writer, reader) }

    private suspend fun CoroutineScope.waitsBehindTheWrite(
        writer: TcpConnection,
        reader: TcpConnection,
    ) {
        val writing = async(start = CoroutineStart.UNDISPATCHED) { writer.writeOrThrow(message(), Duration.INFINITE) }
        val first = reader.readSome().fold({ it }, { error("no first bytes: $it") }) // a part is out, and the rest waits for this reader
        val closing = async(start = CoroutineStart.UNDISPATCHED) { writer.closeWrite() }
        val got = reader.readTheMessage(first)
        assertEquals(SIZE, got.bytes, "the reads ended with ${got.end} after a part of the message")
        writing.await()
        // Apple has no half-close under TLS, and says so.
        closing.await().fold({
            assertEquals<Any>(End.PeerFinished, reader.readSome().fold({ it }, { it }))
        }, { assertEquals(HalfCloseNotOnTheWire, it) })
    }

    /** The rest of a message whose caller was cancelled still goes, where the link goes on; a link that ends for it never says it finished. */
    private suspend fun CoroutineScope.neverEndsHalfAMessage(
        writer: TcpConnection,
        reader: TcpConnection,
    ) {
        val writing = launch(start = CoroutineStart.UNDISPATCHED) { writer.writeOrThrow(message(), Duration.INFINITE) }
        val first = reader.readSome().fold({ it }, { error("no first bytes: $it") })
        withTimeout(20.seconds) { writing.cancelAndJoin() }
        val closing = async(start = CoroutineStart.UNDISPATCHED) { writer.closeWrite() }
        // What the cancelled write did not send never comes: the reader waits out its deadline, and a deadline that ends it is an end the test accepts.
        val got = reader.readTheMessage(first, Deadline.Within(CUT_MESSAGE_WAIT))
        if (got.end == End.PeerFinished) assertEquals(SIZE, got.bytes, "a clean end came after a part of the message")
        closing.await()
    }

    /** What the reader got: [bytes], and what ended its reads before the whole message, or null. */
    private class Got(
        val bytes: Int,
        val end: Failure?,
    )

    private suspend fun TcpConnection.readTheMessage(
        first: Int,
        deadline: Deadline = Deadline.Within(20.seconds),
    ): Got {
        var bytes = first
        while (bytes < SIZE) read(deadline) { remaining.also { skip() } }.fold({ bytes += it }, { return Got(bytes, it) })
        return Got(bytes, null)
    }

    /** How many bytes one read brought. */
    private suspend fun TcpConnection.readSome() = read(Deadline.Within(20.seconds)) { remaining.also { skip() } }

    private fun withPair(block: suspend CoroutineScope.(writer: TcpConnection, reader: TcpConnection) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val connections = server.bindLoopback()
            val first = CompletableDeferred<TcpConnection>()
            val accepting = launch { connections.collect { first.complete(it.asTestConnection()) } }
            val writer = connected(server.port().number, tls = null)
            val reader = withTimeout(10.seconds) { first.await() }
            try {
                block(writer, reader)
            } finally {
                writer.closeInBackground()
                reader.closeInBackground()
                server.close()
                accepting.cancel()
            }
        }

    private fun withTlsPair(block: suspend CoroutineScope.(writer: TcpConnection, reader: TcpConnection) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val accepted = CompletableDeferred<TcpConnection>()
            val over = CompletableDeferred<Unit>()
            withTlsServer(
                CloseWriteAfterWaitingWritesTests::class,
                handler = {
                    accepted.complete(this)
                    over.await()
                },
            ) { port ->
                val writer = connected(port, tls = TlsConfig.Insecure)
                try {
                    block(writer, withTimeout(10.seconds) { accepted.await() })
                } finally {
                    writer.closeInBackground()
                    over.complete(Unit)
                }
            }
        }

    private suspend fun connected(
        port: Int,
        tls: TlsConfig?,
    ): TcpConnection {
        val config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
        val dial = Dial(LOOPBACK_V4, port)
        val made =
            if (tls ==
                null
            ) {
                TcpConnection.connect(dial, ClientTls.Plaintext, config = config)
            } else {
                TcpConnection.connect(dial, tls, config = config)
            }
        return made.orReturn { error("no connection: $it") }
    }

    /** More than both ends' kernel buffers take, so its write waits for the reader. */
    private fun message(): ReadBuffer =
        BufferFactory.Default.allocate(32.MiB).also {
            it.position(it.capacity)
            it.resetForRead()
        }

    private companion object {
        const val SIZE = 32 * 1024 * 1024
        val CUT_MESSAGE_WAIT = 3.seconds
    }
}
