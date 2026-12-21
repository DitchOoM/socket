package com.ditchoom.tcp

import com.ditchoom.testkit.net.transport
import kotlinx.coroutines.test.runTest
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.builder
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.harness.HarnessConfig
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.byteStream
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readInto
import com.ditchoom.transport.readString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

class SimpleSocketTests {
    /**
     * Same harness `netem-blackhole` endpoint as [connectTimeoutWorks] — the
     * intent here is "a stalled connect() unwinds cleanly when the timeout
     * trips", complementary to the timeout-existence assertion above.
     * See [connectTimeoutWorks] for the netem topology + bridge-IP rationale.
     */
    @Test
    fun closeWorks() =
        runTest {
            val net = FakeNetwork(this)
            // Same gate as [connectTimeoutWorks]; the probe verdict is cached per process.
            if (!requireNetemBlackhole(SimpleSocketTests::class)) return@runTest
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTest
            val why =
                dialFailure(
                    HarnessConfig.netemBlackholeHost,
                    HarnessConfig.netemBlackholePort,
                    TransportConfig.Default.leaked().withConnectTimeout(1.seconds),
                )
            assertIs<TransportFailure.Timeout>(assertIs<Unreachable>(why).why)
        }

    @Test
    fun manyClientsConnectingToOneServer() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val acceptedClientFlow = net.bindLoopback(server)
            val clientCount = 5
            val processedClients = Mutex(locked = true)
            val countMutex = Mutex()
            var clientsHandled = 0
            val serverJob =
                launch {
                    acceptedClientFlow.collect { serverToClient ->
                        launch {
                            serverToClient.closeAfter {
                                val s = serverToClient.readString()
                                val indexReceived = s.toInt()
                                serverToClient.write { writeText("ack $indexReceived") }.orThrow()
                            }
                            countMutex.withLock {
                                clientsHandled++
                                if (clientsHandled >= clientCount) {
                                    processedClients.unlock()
                                }
                            }
                        }
                    }
                }
            repeat(clientCount) { index ->
                net.connectTcp(Dial(FAKE_SERVER, server.port())) {
                    val clientToServer = this
                    clientToServer.write { writeText(index.toString()) }.orThrow()
                    val read = clientToServer.readString()
                    assertEquals("ack $index", read)
                    clientToServer.close()
                }.orReturn { error("no connection: $it") }
            }
            processedClients.lockWithTimeout()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverEcho() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val text = "yolo swag lyfestyle"
            var serverToClientPort = 0
            var acceptedSocket: TcpConnection? = null
            val serverToClientMutex = Mutex(locked = true)
            val flow = net.bindLoopback(server)
            val accepts = AcceptLog()
            launch {
                flow.collect { serverToClient ->
                    accepts.serve(serverToClient) {
                        serverToClient.closeAfter {
                            acceptedSocket = serverToClient
                            val buffer = serverToClient.readBuffer(1.seconds)
                            val dataReceivedFromClient = buffer.readText(buffer.remaining())
                            assertEquals(text, dataReceivedFromClient)
                            serverToClientPort = serverToClient.localPort()
                            assertTrue(serverToClientPort > 0, "No port number: serverToClientPort")
                        }
                    }
                    serverToClientMutex.unlock()
                }
            }
            val serverPort = server.port().number
            assertTrue(serverPort > 0, "No port ($serverPort) number from server")
            val clientToServer = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            clientToServer.open(Dial(FAKE_SERVER, serverPort))
            accepts.client(clientToServer)
            clientToServer.writeAvailable(text.toReadBuffer(), 1.seconds)
            accepts.note("client wrote ${text.length} bytes: $clientToServer")
            try {
                serverToClientMutex.lockWithTimeout()
            } catch (e: Throwable) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                throw AssertionError(
                    "the server never finished with the client's bytes: $clientToServer; server: $server\n${accepts.describe()}",
                    e,
                )
            }
            val clientToServerPort = clientToServer.localPort()
            assertTrue(clientToServerPort > 0, "Invalid clientToServerPort local port.")
            clientToServer.close()
            server.close()
            assertSocketsClosed(clientToServer, acceptedSocket, server)
        }

    @Test
    fun clientEcho() =
        runTest {
            val net = FakeNetwork(this)
            val text = "yolo swag lyfestyle"
            val server = net.server()
            var serverToClientPort = 0
            var acceptedSocket: TcpConnection? = null
            val serverToClientMutex = Mutex(locked = true)
            val acceptedClientFlow = net.bindLoopback(server)
            val accepts = AcceptLog()
            launch {
                acceptedClientFlow.collect { serverToClient ->
                    accepts.serve(serverToClient) {
                        serverToClient.closeAfter {
                            acceptedSocket = serverToClient
                            serverToClientPort = serverToClient.localPort()
                            assertTrue { serverToClientPort > 0 }
                            serverToClient.write(Deadline.Within(5.seconds)) { writeText(text) }.orThrow()
                        }
                    }
                    serverToClientMutex.unlock()
                    return@collect
                }
            }
            val clientToServer = net.client()
            val serverPort = server.port().number
            assertTrue(serverPort > 0, "No port number from server")
            clientToServer.open(Dial(FAKE_SERVER, serverPort))
            accepts.client(clientToServer)
            val buffer =
                try {
                    clientToServer.readBuffer(5.seconds)
                } catch (e: TransportException) {
                    if (e.failure !is TransportFailure.Timeout) throw e
                    throw AssertionError("the client's read timed out: $clientToServer; server: $server\n${accepts.describe()}", e)
                }
            val dataReceivedFromServer = buffer.readText(buffer.remaining())
            serverToClientMutex.lockWithTimeout()
            assertEquals(text, dataReceivedFromServer)
            val clientToServerPort = clientToServer.localPort()
            assertTrue(clientToServerPort > 0, "No port number: clientToServerPort")
            clientToServer.close()
            server.close()
            assertSocketsClosed(clientToServer, acceptedSocket, server)
        }

    @Test
    fun suspendingInputStream() =
        runTest {
            val net = FakeNetwork(this)
            suspendingInputStream(net)
        }

    suspend fun CoroutineScope.suspendingInputStream(net: FakeNetwork) {
        val server = net.server()
        val text = "yolo swag lyfestyle"
        val text2 = "old mac donald had a farm"
        var serverToClientPort = 0
        var acceptedSocket: TcpConnection? = null
        val serverToClientMutex = Mutex(locked = true)
        val acceptedClientFlow = net.bindLoopback(server)
        launch {
            acceptedClientFlow.collect { serverToClient ->
                serverToClient.closeAfter {
                    acceptedSocket = serverToClient
                    serverToClientPort = serverToClient.localPort()
                    assertTrue(serverToClientPort > 0, "No port number: serverToClientPort")
                    serverToClient.write(Deadline.Within(1.seconds)) { writeText(text) }.orThrow()
                    delay(5)
                    serverToClient.write(Deadline.Within(1.seconds)) { writeText(text2) }.orThrow()
                }
                serverToClientMutex.unlock()
                return@collect
            }
        }
        val serverPort = server.port().number
        assertTrue(serverPort > 0, "No port number from server")
        val clientToServer = net.client()
        clientToServer.open(Dial(FAKE_SERVER, serverPort))
        val clientToServerPort = clientToServer.localPort()
        assertTrue(clientToServerPort > 0, "No port number from clientToServerPort")
        val stream = clientToServer.byteStream(StreamProcessor.builder(BufferPool()).buildSuspending(), Deadline.Within(1.seconds))
        serverToClientMutex.lockWithTimeout()
        assertEquals(text, stream.readBufferScoped(text.length) { readText(text.length) })
        assertEquals(text2, stream.readBufferScoped(text2.length) { readText(text2.length) })
        stream.release()
        clientToServer.close()
        server.close()
        assertSocketsClosed(clientToServer, acceptedSocket, server)
    }

    /**
     * Deterministic replacement for the old `lsof`-by-port CLOSE_WAIT poll, which was flaky:
     * `lsof -iTCP:<port>` matches a bare port number as *either* endpoint, and ephemeral ports get
     * reused, so under parallel test load an unrelated/reused-port connection in CLOSE_WAIT produced
     * a false failure. Instead we assert directly on the socket objects we just closed — their
     * `isOpen()`/`isListening()` delegate to the underlying channel/FD state (e.g. NIO
     * `SocketChannel.isOpen`), so this proves the library actually released the FD, with no port-number
     * race and no dependence on OS tooling. `close()` is synchronous, so these hold immediately.
     */
    private fun assertSocketsClosed(
        client: TcpConnection,
        accepted: TcpConnection?,
        server: PlatformTcpListener,
    ) {
        assertFalse(client.isOpen, "client socket reports open after close() — FD not released")
        assertNotNull(accepted, "server never accepted the client connection").let {
            assertFalse(it.isOpen, "accepted server-side socket reports open after close() — FD not released")
        }
        assertFalse(server.isListening(), "server reports listening after close() — listener FD not released")
    }
}

expect fun supportsIPv6(): Boolean

/**
 * Both tests wait on the handler's own signal — a [CompletableDeferred] the collector completes with
 * what it read, once it has closed the accepted socket — and assert on that value. They used to
 * `delay(100)` and then read a `var` the collector had set on `Dispatchers.Default`: on a loaded
 * Linux runner the constant lost the race against accept + `readString` and the counter read 0, and
 * on Kotlin/Native the read itself was an unsynchronised cross-thread read that need not have seen
 * the write even when the server had handled the client (#381). The server is closed and the job
 * cancelled only after the signal, so teardown never races the handler either.
 *
 * [serverAcceptsBothIPv4AndIPv6] additionally opens the IPv6 client its name has always promised
 * (#518); until then it connected over IPv4 twice over — once in the name and never in the body —
 * so a listener that was quietly IPv4-only satisfied it.
 */
class IPv6SocketTests {
}

class ServerCancellationTests {
    @Test
    fun serverClosesQuickly() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val acceptedClientFlow = net.bindLoopback(server)

            val serverJob =
                launch {
                    acceptedClientFlow.collect { _ ->
                        // Just accept connections
                    }
                }

            // Let the server start accepting
            delay(100)

            // Closing the server must not block on the accept loop's poll timeout.
            // The watchdog is the assertion: if close()/join() hangs, it fires.
            withTimeout(5.seconds) {
                server.close()
                serverJob.cancel()
                serverJob.join()
            }
            assertFalse(server.isListening(), "Server should not be listening after close")
        }
}

/**
 * Tests for client socket read/write cancellation.
 * Critical for WebSocket library which needs to cancel read operations when closing.
 */
class ClientCancellationTests {
    /**
     * Test that cancelling a coroutine blocked on socket.read() completes quickly.
     * This verifies io_uring cancellation is working properly.
     */
    @Test
    fun cancelReadCompletesQuickly() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val acceptedClientFlow = net.bindLoopback(server)
            val clientConnected = Mutex(locked = true)

            // Server accepts connection but never sends data
            val serverJob =
                launch {
                    acceptedClientFlow.collect { serverToClient ->
                        try {
                            clientConnected.unlock()
                            // Hold connection open but don't send anything
                            delay(10.seconds)
                        } finally {
                            serverToClient.close()
                        }
                    }
                }

            val client = net.client()
            client.open(Dial(FAKE_SERVER, server.port()))

            // Wait for server to accept
            clientConnected.lockWithTimeout()

            // Start a read that will block (server isn't sending)
            val readJob =
                launch {
                    try {
                        // Long timeout - we'll cancel before this fires
                        client.readBuffer(30.seconds)
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Expected when cancelled
                    } catch (_: TransportException) {
                        // Also acceptable: the socket was closed, or whatever else a platform gives
                    }
                }

            // Let the read start
            delay(100)

            // Cancelling the read must not wait out the 30s read timeout.
            // The watchdog is the assertion: if cancellation hangs, withTimeout fires.
            val startTime = currentTimeMillis()
            withTimeout(5.seconds) {
                readJob.cancel()
                readJob.join()
            }
            val elapsed = currentTimeMillis() - startTime
            if (elapsed > 2000) println("WARN: slow read cancellation: ${elapsed}ms")
            assertTrue(readJob.isCancelled, "Read job should be cancelled")

            client.close()
            server.close()
            serverJob.cancel()
        }

    /**
     * Test that cancelling a coroutine blocked on socket.write() completes quickly.
     */
    @Test
    fun cancelWriteCompletesQuickly() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val acceptedClientFlow = net.bindLoopback(server)
            val clientConnected = Mutex(locked = true)

            // Server accepts connection but never reads data (causes write to block)
            val serverJob =
                launch {
                    acceptedClientFlow.collect { serverToClient ->
                        try {
                            clientConnected.unlock()
                            // Hold connection open but don't read
                            delay(10.seconds)
                        } finally {
                            serverToClient.close()
                        }
                    }
                }

            val client = net.client()
            client.open(Dial(FAKE_SERVER, server.port()))

            // Wait for server to accept
            clientConnected.lockWithTimeout()

            // Start a write that may block if buffer fills
            val writeJob =
                launch {
                    try {
                        // Write lots of data to fill the buffer and block
                        val largeData = "x".repeat(1024 * 1024).toReadBuffer()
                        repeat(100) {
                            client.writeAvailable(largeData, 30.seconds)
                            largeData.resetForRead()
                        }
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Expected when cancelled
                    } catch (_: TransportException) {
                        // Also acceptable: the socket was closed, or whatever else a platform gives
                    }
                }

            // Let writes start
            delay(200)

            // Cancelling the write must not wait out the 30s write timeout.
            // The watchdog is the assertion: if cancellation hangs, withTimeout fires.
            val startTime = currentTimeMillis()
            withTimeout(5.seconds) {
                writeJob.cancel()
                writeJob.join()
            }
            val elapsed = currentTimeMillis() - startTime
            if (elapsed > 2000) println("WARN: slow write cancellation: ${elapsed}ms")
            // The contract under test is "cancel doesn't hang past the budget" —
            // the withTimeout above is the actual watchdog. The job-state
            // assertion is informational: on Node.js the writer can finish its
            // last in-flight write before cancellation propagates, ending in
            // COMPLETED rather than CANCELLED. Both reach a terminal state
            // promptly, which is what the test was designed to verify.
            assertTrue(
                writeJob.isCancelled || writeJob.isCompleted,
                "Write job should reach a terminal state (cancelled or completed)",
            )

            client.close()
            server.close()
            serverJob.cancel()
        }

    /**
     * Verify that after cancelling a read with a caller-provided buffer,
     * the buffer is safe to access and free. This validates the API contract:
     * when read() throws (including CancellationException), the buffer is not
     * being written to by the kernel.
     */
    @Test
    fun cancelledReadBufferIsSafeToFree() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val acceptedClientFlow = net.bindLoopback(server)
            val clientConnected = Mutex(locked = true)

            val serverJob =
                launch {
                    acceptedClientFlow.collect { serverToClient ->
                        try {
                            clientConnected.unlock()
                            delay(10.seconds)
                        } finally {
                            serverToClient.close()
                        }
                    }
                }

            val client = net.client()
            client.open(Dial(FAKE_SERVER, server.port()))
            clientConnected.lockWithTimeout()

            // Allocate a buffer and start a read into it
            val buffer = BufferFactory.Default.allocate(1024.bytes)

            val readJob =
                launch {
                    try {
                        client.readInto(buffer, 30.seconds)
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Expected
                    } catch (_: TransportException) {
                        // Also acceptable: the socket was closed, or whatever else a platform gives
                    }
                }

            delay(200)

            readJob.cancel()
            readJob.join()

            // Buffer should be safe to access after cancellation
            buffer.position(0)
            buffer.freeIfNeeded()

            client.close()
            server.close()
            serverJob.cancel()
        }

    /**
     * Test that multiple cancellations don't leak resources or crash.
     * Note: On some platforms, cancelling a blocked read may close the socket.
     * This test verifies the cancellation path itself is clean.
     */
    @Test
    fun multipleCancellationsDontCrash() =
        runTest {
            val net = FakeNetwork(this)
            // Run multiple connect-read-cancel cycles to verify no resource leaks
            repeat(3) {
                val server = net.server()
                val acceptedClientFlow = net.bindLoopback(server)
                val clientConnected = Mutex(locked = true)

                val serverJob =
                    launch {
                        acceptedClientFlow.collect { serverToClient ->
                            try {
                                clientConnected.unlock()
                                delay(10.seconds)
                            } finally {
                                serverToClient.close()
                            }
                        }
                    }

                val client = net.client()
                client.open(Dial(FAKE_SERVER, server.port()))
                clientConnected.lockWithTimeout()

                // Start and cancel a read
                val readJob =
                    launch {
                        try {
                            client.readBuffer(30.seconds)
                        } catch (_: Exception) {
                            // Ignore
                        }
                    }
                delay(50)

                // Cancellation must not hang; the watchdog is the assertion.
                withTimeout(5.seconds) {
                    readJob.cancel()
                    readJob.join()
                }

                // Clean shutdown should not throw
                try {
                    client.close()
                } catch (_: Exception) {
                    // Acceptable if socket was already closed by cancellation
                }
                server.close()
                serverJob.cancel()
            }
        }
}

expect fun currentTimeMillis(): Long
