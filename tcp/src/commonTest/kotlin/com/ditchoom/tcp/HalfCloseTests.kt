package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readCopyOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Half-close on real loopback TCP: a side that ends its direction ([shutdownWrite]) is read to its end by the peer,
 * and still reads what the peer writes after that. Every platform with sockets (Node, not the browser).
 */
class HalfCloseTests {
    /** The listener each test serves on; a platform's own test swaps in another of its servers. */
    internal var newServer: () -> TcpListener = { TcpListener.allocate() }

    @Test
    fun aClientThatEndsItsDirectionReadsWhatThePeerWritesAfterReadingThatEnd() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val serverRead = CompletableDeferred<String>()
            val server = newServer()
            val accepted = server.bindLoopback()
            val serving =
                launch(Dispatchers.Default) {
                    accepted.collect { socket ->
                        launch {
                            // Reads the client to its end first, then answers: the answer can only follow the end.
                            val got = readToEnd(socket)
                            serverRead.complete(got)
                            socket.writeFully(ascii("pong:$got"))
                            socket.close()
                        }
                    }
                }
            val client = TcpConnection.allocate()
            client.open(server.port(), LOOPBACK)
            client.writeFully(ascii("ping"))
            assertEquals(WriteShutdown.Sent, client.shutdownWrite())
            assertEquals("ping", withTimeout(10.seconds) { serverRead.await() })
            assertEquals("pong:ping", withTimeout(10.seconds) { readToEnd(client) })
            client.close()
            server.close()
            serving.cancel()
        }

    @Test
    fun anAcceptedConnectionThatEndsItsDirectionReadsWhatTheClientWritesAfterReadingThatEnd() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val serverRead = CompletableDeferred<String>()
            val server = newServer()
            val accepted = server.bindLoopback()
            val serving =
                launch(Dispatchers.Default) {
                    accepted.collect { socket ->
                        launch {
                            socket.writeFully(ascii("hello"))
                            check(socket.shutdownWrite() == WriteShutdown.Sent) { "no half-close on $socket" }
                            serverRead.complete(readToEnd(socket))
                            socket.close()
                        }
                    }
                }
            val client = TcpConnection.allocate()
            client.open(server.port(), LOOPBACK)
            assertEquals("hello", withTimeout(10.seconds) { readToEnd(client) })
            client.writeFully(ascii("back"))
            client.close()
            assertEquals("back", withTimeout(10.seconds) { serverRead.await() })
            server.close()
            serving.cancel()
        }

    @Test
    fun aTlsClientThatEndsItsDirectionReadsWhatThePeerWritesAfterReadingThatEnd() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotStartNodeTlsServerHere(HalfCloseTests::class)) return@runTestNoTimeSkipping
            if (skippedOnArt(HalfCloseTests::class, ART_NO_HALF_CLOSE)) return@runTestNoTimeSkipping
            val server = startAlpnTlsServer(ServerAlpn.Absent)
            try {
                TcpConnection
                    .connect(
                        LOOPBACK,
                        server.port,
                        (TransportConfig.Default.leaked().withConnectTimeout(10.seconds)).withTls(TlsConfig.Insecure),
                    ) {
                        val it = this
                        it.writeFully(ascii("ping"))
                        val shutdown = it.shutdownWrite()
                        assertEquals(tlsWriteShutdown, shutdown)
                        if (shutdown == WriteShutdown.Unsupported) return@connect
                        // The server echoes, and writes its trailer only once it read our close_notify.
                        assertEquals("ping$TLS_SERVER_TRAILER", withTimeout(10.seconds) { readToEnd(it) })
                    }.orReturn { error("no connection: $it") }
            } finally {
                server.close()
            }
        }

    private suspend fun readToEnd(socket: TcpConnection): String {
        val text = StringBuilder()
        while (true) {
            val b = socket.readCopyOrNull() ?: return text.toString()
            while (b.hasRemaining()) text.append((b.readByte().toInt() and 0xFF).toChar())
            b.freeIfNeeded()
        }
    }

    private suspend fun TcpConnection.writeFully(buffer: ReadBuffer) {
        while (buffer.hasRemaining()) writeAvailable(buffer, Duration.INFINITE)
    }

    private fun ascii(text: String): ReadBuffer {
        val b = BufferFactory.managed().allocate(text.length.bytes)
        for (c in text) b.writeByte(c.code.toByte())
        b.resetForRead()
        return b
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
