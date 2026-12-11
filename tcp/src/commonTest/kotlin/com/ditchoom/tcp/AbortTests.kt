package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.tcp.harness.NonDrainingPeer
import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.Deadline
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.LinkFailures
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.read
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * `abort()` resets the connection: the peer sees a reset and not an end of stream, what was parked on the socket fails as
 * closed at once, and calling it again, or after a close, harms nothing.
 */
class AbortTests {
    private fun chunk(size: Int): ReadBuffer {
        val b = BufferFactory.Default.allocate(size.bytes)
        b.position(size)
        b.resetForRead()
        return b
    }

    private fun withConnectedPair(block: suspend CoroutineScope.(client: ClientSocket, accepted: ClientSocket) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val server = ServerSocket.allocate()
            val connections = server.bindLoopback()
            val first = CompletableDeferred<ClientSocket>()
            val accepting = launch(Dispatchers.Default) { connections.collect { first.complete(it) } }
            val client = ClientSocket.allocate(TransportConfig.Default.withConnectTimeout(5.seconds))
            try {
                client.open(server.port(), "127.0.0.1")
                val accepted = withTimeout(5.seconds) { first.await() }
                try {
                    block(client, accepted)
                } finally {
                    runCatching { accepted.close() }
                }
            } finally {
                runCatching { client.close() }
                server.close()
                accepting.cancel()
            }
        }

    @Test
    fun thePeerSeesAResetNotAnEndOfStream() =
        withConnectedPair { client, accepted ->
            client.abort()
            val why = accepted.read(Deadline.Within(5.seconds)) { }.fold({ fail("a read after the peer's abort returned $it") }, { it })
            assertTrue(why is End.PeerReset, "the peer saw $why, not a reset")
        }

    @Test
    fun aReadParkedOnTheSocketFailsAsClosedAtOnce() =
        withConnectedPair { client, _ ->
            val parked = async(Dispatchers.Default) { client.read(Deadline.UntilClosed) { } }
            delay(300.milliseconds)
            assertTrue(parked.isActive, "the read returned before the abort")
            val started = TimeSource.Monotonic.markNow()
            client.abort()
            val why = withTimeout(5.seconds) { parked.await() }.fold({ fail("a read parked at the abort returned $it") }, { it })
            assertEquals(LinkFailures.weClosed, why)
            assertTrue(started.elapsedNow() < 2.seconds, "the parked read took ${started.elapsedNow()} to fail")
        }

    @Test
    fun readsAndWritesAfterAnAbortFailAsClosed() =
        withConnectedPair { client, _ ->
            client.abort()
            assertTrue(!client.isOpen)
            assertFailsWith<SocketClosedException> { client.write(chunk(16), Duration.INFINITE) }
            val why = client.read(Deadline.Within(2.seconds)) { }.fold({ fail("a read after the abort returned $it") }, { it })
            assertEquals(LinkFailures.weClosed, why)
        }

    @Test
    fun abortIsIdempotentAndHarmlessAfterAClose() =
        withConnectedPair { client, _ ->
            client.abort()
            client.abort()
            client.close()
            client.abort()
        }

    @Test
    fun abortAfterACloseIsHarmless() =
        withConnectedPair { client, _ ->
            client.close()
            client.abort()
            client.abort()
        }

    @Test
    fun aWriteParkedOnAPeerThatReadsNothingFailsAtOnceAndWhatIsUnsentIsNotDelivered() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!networkCapabilities().transports.contains(TransportKind.TCP) || !nonDrainingPeerIsReliable()) return@runTestNoTimeSkipping
            val peer = NonDrainingPeer.start()
            val client =
                ClientSocket.allocate(
                    TransportConfig.Default
                        .withConnectTimeout(5.seconds)
                        .withIo(IoTuning.Default.withSendBuffer(NonDrainingPeer.SMALL_SOCKET_BUFFER.bytes)),
                )
            try {
                client.open(peer.port, "127.0.0.1")
                val server = peer.awaitAccepted()
                var completed = 0
                val failure = CompletableDeferred<Throwable>()
                val writer =
                    launch(Dispatchers.Default) {
                        try {
                            while (true) {
                                client.write(chunk(64 * 1024), Duration.INFINITE)
                                completed++
                            }
                        } catch (e: Throwable) {
                            failure.complete(e)
                        }
                    }
                var seen = -1
                while (seen != completed) {
                    seen = completed
                    delay(700.milliseconds)
                }
                assertTrue(writer.isActive, "the writer ended before it parked")
                val issued = (completed + 1) * 64L * 1024
                val started = TimeSource.Monotonic.markNow()
                client.abort()
                val error = withTimeout(5.seconds) { failure.await() }
                assertTrue(started.elapsedNow() < 2.seconds, "the parked write took ${started.elapsedNow()} to fail")
                assertTrue(error is SocketClosedException, "the parked write failed with $error")
                var delivered = 0L
                var ended: Any? = null
                while (ended == null) {
                    val step: Any? =
                        server
                            .read(Deadline.Within(5.seconds)) {
                                delivered += it.remaining.toLong()
                                it.skip()
                                0
                            }.fold({ _ -> null }, { why -> why })
                    ended = step
                }
                assertTrue(delivered < issued, "everything issued ($issued) was delivered ($delivered) despite the reset")
            } finally {
                runCatching { client.close() }
                peer.close()
            }
        }
}
