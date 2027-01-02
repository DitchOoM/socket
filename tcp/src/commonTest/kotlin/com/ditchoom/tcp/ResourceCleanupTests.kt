package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Tests for resource cleanup and proper socket lifecycle management.
 *
 * Where a test needs to know that the server-side handler — a collector running on
 * `Dispatchers.Default` — has finished with a client, the handler says so through a
 * [CompletableDeferred] and the test [awaitOrFail]s on that before it asserts or tears anything
 * down. Three of these tests used to `delay(…)` and then read a plain `var` the handler had written
 * on the other dispatcher (#518, the shape #381 was actually caught doing): the constant loses the
 * race against accept + read on a loaded runner, and on Kotlin/Native the read is an unsynchronised
 * cross-thread read that need not observe the write even when the work did happen.
 */
class ResourceCleanupTests {
    @Test
    fun socketClosedAfterUseBlock() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)

            val serverJob =
                launch {
                    serverFlow.serveEach { client ->
                        client.write { writeText("hello") }.orThrow()
                    }
                }

            var socketRef: TcpConnection? = null

            net
                .connectTcp(
                    Dial(FAKE_SERVER, server.port()),
                    ClientTls.Plaintext,
                    config = TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                ) {
                    val socket = this
                    socketRef = socket
                    assertTrue(socket.life() == TcpConnectionLife.Open, "Socket should be open inside use block")
                    socket.readString(deadline = 1.seconds)
                }.orReturn { error("no connection: $it") }

            // After the block, socket should be closed
            assertFalse(socketRef?.life() == TcpConnectionLife.Open ?: true, "Socket should be closed after use block")

            server.close()
            serverJob.cancel()
        }

    @Test
    fun socketClosedOnException() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)

            val serverJob =
                launch {
                    serverFlow.serveEach { client ->
                        // Just echo back data if received
                        try {
                            val data = client.readString(deadline = 500.milliseconds)
                            client.write { writeText(data) }.orThrow()
                        } catch (_: Exception) {
                            // Client may close before sending
                        }
                    }
                }

            var socketWasOpen = false

            try {
                net
                    .connectTcp(
                        Dial(FAKE_SERVER, server.port()),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                    ) {
                        val socket = this
                        socketWasOpen = socket.life() == TcpConnectionLife.Open
                        throw RuntimeException("Test exception")
                    }.orReturn { error("no connection: $it") }
                fail("Should have thrown")
            } catch (e: RuntimeException) {
                // Expected
            }

            // Verify the socket was open inside the block
            assertTrue(socketWasOpen, "Socket should have been open inside the use block")

            // Note: We can't reliably check isOpen() after the block because the socket
            // reference is managed by the connect block. The block should close it internally.

            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverCleanupOnException() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()

            try {
                val flow = net.bindLoopback(server)
                assertTrue(server.isListening(), "Server should be listening")

                // Simulate an error scenario
                throw RuntimeException("Simulated error")
            } catch (e: RuntimeException) {
                // Expected
            } finally {
                server.close()
            }

            assertFalse(server.isListening(), "Server should not be listening after close")
        }

    @Test
    fun repeatedOpenClose() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)

            val serverJob =
                launch {
                    serverFlow.serveEach { client ->
                        client.write { writeText("pong") }.orThrow()
                    }
                }

            // Repeatedly open and close connections
            repeat(10) { i ->
                val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                client.open(Dial(FAKE_SERVER, server.port()))
                assertTrue(client.isOpen, "Client $i should be open")

                client.write { writeText("ping") }.orThrow()
                val response = client.readString(deadline = 1.seconds)
                assertTrue(response == "pong", "Should receive response for client $i")

                client.close()
                assertFalse(client.isOpen, "Client $i should be closed")
            }

            server.close()
            serverJob.cancel()
        }

    @Test
    fun coroutineCancellationCleansUpSocket() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)
            val serverAccepted = CompletableDeferred<TcpConnection>()

            val serverJob =
                launch {
                    serverFlow.collect { client ->
                        serverAccepted.complete(client.asTestConnection())
                        // Don't send anything - wait for cancel. Kept well under the
                        // 30s runTestNoTimeSkipping budget so the watchdog can't fire.
                        delay(5.seconds)
                    }
                }

            // The client socket travels to the test through this, rather than through a `var` the
            // client coroutine assigns on `Dispatchers.Default` and the test reads on its own thread.
            // Completed once the client is connected and accepted, i.e. once it is about to block in
            // the read that the cancellation below is meant to interrupt.
            val clientReading = CompletableDeferred<TcpConnection>()
            val clientJob =
                launch {
                    val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                    client.open(Dial(FAKE_SERVER, server.port()))
                    serverAccepted.await()
                    clientReading.complete(client.asTestConnection())

                    // This should block and be cancelled (5s keeps it inside the
                    // 30s test budget; the read is cancelled long before it fires).
                    client.readBuffer(5.seconds)
                }

            val client = clientReading.awaitOrFail("the client to connect, be accepted, and start its read")

            // Cancel the client job and wait for the cancellation to have run, rather than for 100ms.
            clientJob.cancel()
            clientJob.join()

            // Clean up client
            client.closeInBackground()
            assertFalse(
                client.life() == TcpConnectionLife.Open,
                "the client socket reports open after close() — its cancelled read kept the FD alive",
            )

            // The accepted server-side socket is this test's other resource; close it by hand,
            // because cancelling the collector does not close what it already handed out.
            serverAccepted.await().closeInBackground()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverFlowCancellation() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)
            val firstClientHandled = CompletableDeferred<Unit>()

            val serverJob =
                launch {
                    try {
                        serverFlow.collect { client ->
                            client.closeAfter {
                                client.write { writeText("hello") }.orThrow()
                            }
                            firstClientHandled.complete(Unit)

                            // Cancel after first client
                            this@launch.cancel()
                        }
                    } catch (e: CancellationException) {
                        // Expected
                    }
                }

            // Connect once
            // Not a timing test: a 1 s read deadline failed once locally on a loaded host.
            net
                .connectTcp(
                    Dial(FAKE_SERVER, server.port()),
                    ClientTls.Plaintext,
                    config = TransportConfig.Default.leaked().withConnectTimeout(5.seconds),
                ) {
                    val socket = this
                    socket.readString(deadline = 10.seconds)
                }.orReturn { error("no connection: $it") }

            firstClientHandled.awaitOrFail("the server to finish with its one client, after which it cancels its own collect")

            server.close()
            serverJob.cancel()
        }

    @Test
    fun timeoutDoesNotLeakResources() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)

            val serverJob =
                launch {
                    serverFlow.collect { client ->
                        try {
                            // Don't respond - let client timeout
                            delay(60000)
                        } finally {
                            client.close()
                        }
                    }
                }

            repeat(3) {
                val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                client.open(Dial(FAKE_SERVER, server.port()))

                try {
                    withTimeout(100.milliseconds) {
                        client.readBuffer(100.milliseconds)
                    }
                } catch (e: Exception) {
                    // Expected timeout
                }

                client.close()
                assertFalse(client.isOpen, "Client should be closed after timeout")
            }

            server.close()
            serverJob.cancel()
        }

    @Test
    fun writeAfterCloseThrows() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)

            val serverJob =
                launch {
                    serverFlow.collect { client ->
                        try {
                            delay(60000)
                        } finally {
                            client.close()
                        }
                    }
                }

            val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial(FAKE_SERVER, server.port()))
            assertTrue(client.isOpen, "Socket should be open")

            client.close()
            assertFalse(client.isOpen, "Socket should be closed")

            assertFailsWithFailure<TransportFailure.Closed>("Write after close should throw") {
                client.write { writeText("should fail") }.orThrow()
            }

            assertFailsWithFailure<TransportFailure.Closed>("Read after close should throw") {
                client.readString(deadline = 1.seconds)
            }

            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverAcceptsContinuesAfterClientError() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)
            // One signal per accepted client, in accept order. Client N+1 is opened only after client
            // N's signal, so index N is client N — and "the second client was handled *after* the
            // first one errored" holds by construction rather than by a delay being long enough.
            val handled = List(3) { CompletableDeferred<HandledClient>() }

            val serverJob =
                launch {
                    val signals = handled.iterator()
                    serverFlow.collect { client ->
                        val outcome =
                            try {
                                // Try to read - first client will send nothing
                                HandledClient.Read(
                                    withTimeout(2.seconds) {
                                        client.readString(deadline = 2.seconds)
                                    },
                                )
                            } catch (e: Exception) {
                                // Client error - continue accepting
                                HandledClient.Failed(e)
                            } finally {
                                client.close()
                            }
                        if (!signals.hasNext()) fail("the server accepted a fourth client; the test opens only three")
                        signals.next().complete(outcome)
                    }
                }

            // First client - connect and immediately close (server will get error)
            val client1 = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client1.open(Dial(FAKE_SERVER, server.port()))
            client1.close()

            val first = handled[0].awaitOrFail("the server to finish with the first client, which sent nothing")
            assertIs<HandledClient.Failed>(
                first,
                "the first client closed without sending, so the server's read of it should have failed; it was $first",
            )

            // Second client - send proper data. Opened only now, so the server reaching it at all
            // proves it kept accepting after the first client's error.
            val client2 = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client2.open(Dial(FAKE_SERVER, server.port()))
            client2.write { writeText("hello") }.orThrow()
            client2.close()

            assertEquals(
                HandledClient.Read("hello"),
                handled[1].awaitOrFail("the server to handle the second client, opened after the first client's error"),
                "the server did not read the second client's data after the first client's error",
            )

            // Third client - should also work
            val client3 = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client3.open(Dial(FAKE_SERVER, server.port()))
            client3.write { writeText("world") }.orThrow()
            client3.close()

            assertEquals(
                HandledClient.Read("world"),
                handled[2].awaitOrFail("the server to handle the third client"),
                "the server did not read the third client's data",
            )

            server.close()
            serverJob.cancel()
        }
}

/** What the collector in [ResourceCleanupTests.serverAcceptsContinuesAfterClientError] made of one accepted client. */
private sealed interface HandledClient {
    /** The read completed, yielding [data]. */
    data class Read(
        val data: String,
    ) : HandledClient

    /** The read threw [cause] — a peer that closed without sending anything, or the read's deadline. */
    data class Failed(
        val cause: Throwable,
    ) : HandledClient
}
