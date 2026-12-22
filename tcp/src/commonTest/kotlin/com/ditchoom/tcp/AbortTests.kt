package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.read
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.tcp.harness.NonDrainingPeer
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.isClosedFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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

    private fun withConnectedPair(block: suspend CoroutineScope.(client: TcpConnection, accepted: TcpConnection) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val connections = server.bindLoopback()
            val first = CompletableDeferred<TcpConnection>()
            val accepting = launch(Dispatchers.Default) { connections.collect { first.complete(it) } }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            try {
                client.open(Dial("127.0.0.1", server.port()))
                val accepted = withTimeout(5.seconds) { first.await() }
                try {
                    block(client, accepted)
                } finally {
                    // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                    runCatching { accepted.close() }
                }
            } finally {
                // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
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
            // Undispatched: the read runs on this thread until it has nothing to return, so it is parked when launch returns.
            val parked = async(start = CoroutineStart.UNDISPATCHED) { client.read(Deadline.UntilClosed) { } }
            assertTrue(parked.isActive, "the read returned before the abort")
            client.abort()
            // No deadline ends this read: only the abort does, and a read the abort did not wake never returns (the guard fails it).
            val why = withTimeout(HANG_GUARD) { parked.await() }.fold({ fail("a read parked at the abort returned $it") }, { it })
            assertEquals(LinkFailures.weClosed, why)
        }

    @Test
    fun readsAndWritesAfterAnAbortFailAsClosed() =
        withConnectedPair { client, _ ->
            client.abort()
            assertTrue(!client.isOpen)
            assertFailsWithFailure<TransportFailure.Closed> { client.writeAvailable(chunk(16), Duration.INFINITE) }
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
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val peer = NonDrainingPeer.start()
            val client =
                TcpConnection.allocate(
                    TcpConfig.client(
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(5.seconds),
                        options = TcpOptions.Default.withSendBuffer(NonDrainingPeer.SMALL_SOCKET_BUFFER.bytes),
                    ),
                )
            try {
                client.open(Dial("127.0.0.1", peer.port))
                val server = peer.awaitAccepted()
                // One write of far more than every buffer between the two ends holds, to a peer that reads nothing. Undispatched:
                // it runs here until it suspends, so when launch returns the write is parked on the full send buffer.
                val big = chunk(UNSENDABLE)
                val failure = CompletableDeferred<Throwable>()
                val writer =
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            client.writeFully(big, Duration.INFINITE)
                        } catch (e: Throwable) {
                            failure.complete(e)
                        }
                    }
                assertTrue(writer.isActive, "the write finished or failed before the peer read anything; the test cannot park a write")
                val issued = UNSENDABLE.toLong()
                client.abort()
                // The write has no deadline: only the abort ends it, and a write it did not wake never returns (the guard fails it).
                val error = withTimeout(HANG_GUARD) { failure.await() }
                assertTrue(error.isClosedFailure(), "the parked write failed with $error")
                var delivered = 0L
                var ended: Any? = null
                while (ended == null) {
                    val step: Any? =
                        server
                            .read(Deadline.Within(5.seconds)) {
                                delivered += remaining.toLong()
                                skip()
                                0
                            }.fold({ _ -> null }, { why -> why })
                    ended = step
                }
                assertTrue(delivered < issued, "everything issued ($issued) was delivered ($delivered) despite the reset")
            } finally {
                // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                runCatching { client.close() }
                peer.close()
            }
        }

    private companion object {
        val HANG_GUARD = 30.seconds
        const val UNSENDABLE = 64 * 1024 * 1024
    }
}
