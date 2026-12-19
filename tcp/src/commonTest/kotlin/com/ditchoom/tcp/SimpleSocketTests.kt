package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.io.write
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.builder
import com.ditchoom.buffer.writeText
import com.ditchoom.transport.byteStream
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.harness.HarnessConfig
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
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
     * Connect against the harness `netem-blackhole` endpoint — a listener whose
     * eth0 carries a `tc` egress filter dropping every TCP packet it sends from
     * port 14999. ARP is answered, the SYN arrives and is accepted, the SYN-ACK
     * is dropped, the client retransmits its SYN until the 1-second budget fires.
     * (It used to be `netem loss 100%`, which also dropped ARP replies, so the
     * SYN never left this host and Linux answered EHOSTUNREACH instead — PR #501.)
     *
     * Phase-4 migration off the legacy `10.255.255.1` magic IP: that route
     * worked on raw Linux (the kernel default-routes the address into the
     * abyss) but broke on hosts whose default route shunted 10/8 traffic
     * back to a local interface — the test would either fail-fast with
     * ECONNREFUSED or time out for the wrong reason. The netem blackhole
     * gives every platform an identical "SYN accepted, SYN-ACK lost"
     * topology so the timeout assertion is the only variable under test.
     *
     * The host is the *pinned bridge IP* (`HarnessConfig.netemBlackholeHost`),
     * not `harnessHost()` — docker-proxy on a 127.0.0.1 publish would complete
     * the client-side accept locally and break the blackhole semantics
     * (see docker-compose.yml for the rationale).
     */
    @Test
    fun connectTimeoutWorks() =
        runTestNoTimeSkipping {
            // Loud skip when the harness is absent; a FAILURE when it is up and
            // the blackhole answers or is unreachable — see requireNetemBlackhole.
            if (!requireNetemBlackhole(SimpleSocketTests::class)) return@runTestNoTimeSkipping
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            // Only a deadline firing: an unreachable blackhole (one that stopped answering ARP) is another reason.
            val why =
                dialFailure(
                    HarnessConfig.netemBlackholeHost,
                    HarnessConfig.netemBlackholePort,
                    TransportConfig.Default.leaked().withConnectTimeout(1.seconds),
                )
            assertEquals(ConnectionFailureReason.Timeout, assertIs<Unreachable>(why).why)
        }

    @Test
    fun invalidHost() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            // The .invalid TLD is reserved (RFC 2606) and never resolves.
            assertIs<Unreachable>(dialFailure("nonexistent.invalid", 80, TransportConfig.Default.leaked().withConnectTimeout(1.seconds)))
        }

    /**
     * Same harness `netem-blackhole` endpoint as [connectTimeoutWorks] — the
     * intent here is "a stalled connect() unwinds cleanly when the timeout
     * trips", complementary to the timeout-existence assertion above.
     * See [connectTimeoutWorks] for the netem topology + bridge-IP rationale.
     */
    @Test
    fun closeWorks() =
        runTestNoTimeSkipping {
            // Same gate as [connectTimeoutWorks]; the probe verdict is cached per process.
            if (!requireNetemBlackhole(SimpleSocketTests::class)) return@runTestNoTimeSkipping
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val why =
                dialFailure(
                    HarnessConfig.netemBlackholeHost,
                    HarnessConfig.netemBlackholePort,
                    TransportConfig.Default.leaked().withConnectTimeout(1.seconds),
                )
            assertEquals(ConnectionFailureReason.Timeout, assertIs<Unreachable>(why).why)
        }

    @Test
    fun manyClientsConnectingToOneServer() =
        runTestNoTimeSkipping(timeout = 15.seconds) {
            val server = PlatformTcpListener.allocate()
            val acceptedClientFlow = server.bindLoopback()
            val clientCount = 5
            val processedClients = Mutex(locked = true)
            val countMutex = Mutex()
            var clientsHandled = 0
            val serverJob =
                launch(Dispatchers.Default) {
                    acceptedClientFlow.collect { serverToClient ->
                        launch {
                            serverToClient.closeAfter {
                                val s = serverToClient.readString()
                                val indexReceived = s.toInt()
                                serverToClient.write { writeText("ack $indexReceived") }.getOrElse { error("not written: $it") }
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
                connectTcp(Dial(LOOPBACK_V4, server.port())) {
                    val clientToServer = this
                    clientToServer.write { writeText(index.toString()) }.getOrElse { error("not written: $it") }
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
        runTestNoTimeSkipping(3) {
            val server = PlatformTcpListener.allocate()
            val text = "yolo swag lyfestyle"
            var serverToClientPort = 0
            var acceptedSocket: TcpConnection? = null
            val serverToClientMutex = Mutex(locked = true)
            val flow = server.bindLoopback()
            val accepts = AcceptLog()
            launch(Dispatchers.Default) {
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
            val clientToServer = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            clientToServer.open(Dial("localhost", serverPort))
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
        runTestNoTimeSkipping {
            val text = "yolo swag lyfestyle"
            val server = PlatformTcpListener.allocate()
            var serverToClientPort = 0
            var acceptedSocket: TcpConnection? = null
            val serverToClientMutex = Mutex(locked = true)
            val acceptedClientFlow = server.bindLoopback()
            val accepts = AcceptLog()
            launch(Dispatchers.Default) {
                acceptedClientFlow.collect { serverToClient ->
                    accepts.serve(serverToClient) {
                        serverToClient.closeAfter {
                            acceptedSocket = serverToClient
                            serverToClientPort = serverToClient.localPort()
                            assertTrue { serverToClientPort > 0 }
                            serverToClient.write(Deadline.Within(5.seconds)) { writeText(text) }.getOrElse { error("not written: $it") }
                        }
                    }
                    serverToClientMutex.unlock()
                    return@collect
                }
            }
            val clientToServer = TcpConnection.allocate()
            val serverPort = server.port().number
            assertTrue(serverPort > 0, "No port number from server")
            clientToServer.open(Dial("localhost", serverPort))
            accepts.client(clientToServer)
            val buffer =
                try {
                    clientToServer.readBuffer(5.seconds)
                } catch (e: SocketTimeoutException) {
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
        runTestNoTimeSkipping {
            suspendingInputStream()
        }

    suspend fun CoroutineScope.suspendingInputStream() {
        val server = PlatformTcpListener.allocate()
        val text = "yolo swag lyfestyle"
        val text2 = "old mac donald had a farm"
        var serverToClientPort = 0
        var acceptedSocket: TcpConnection? = null
        val serverToClientMutex = Mutex(locked = true)
        val acceptedClientFlow = server.bindLoopback()
        launch(Dispatchers.Default) {
            acceptedClientFlow.collect { serverToClient ->
                serverToClient.closeAfter {
                    acceptedSocket = serverToClient
                    serverToClientPort = serverToClient.localPort()
                    assertTrue(serverToClientPort > 0, "No port number: serverToClientPort")
                    serverToClient.write(Deadline.Within(1.seconds)) { writeText(text) }.getOrElse { error("not written: $it") }
                    delay(5)
                    serverToClient.write(Deadline.Within(1.seconds)) { writeText(text2) }.getOrElse { error("not written: $it") }
                }
                serverToClientMutex.unlock()
                return@collect
            }
        }
        val serverPort = server.port().number
        assertTrue(serverPort > 0, "No port number from server")
        val clientToServer = TcpConnection.allocate()
        clientToServer.open(Dial("localhost", serverPort))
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
    @Test
    fun serverBindsToIPv6() =
        runTestNoTimeSkipping {
            if (!requireIPv6(IPv6SocketTests::class)) return@runTestNoTimeSkipping

            val server = PlatformTcpListener.allocate()
            val text = "ipv6 test"
            val acceptedClientFlow = server.bind(BindTo.at(IpAddress("::"), LocalPort.Ephemeral))
            val serverReceived = CompletableDeferred<String>()
            val serverJob =
                launch(Dispatchers.Default) {
                    acceptedClientFlow.collect { serverToClient ->
                        val received = serverToClient.closeAfter { serverToClient.readString() }
                        serverReceived.complete(received)
                    }
                }

            // Dial the IPv6 loopback, the address this '::' listener owns outright: "localhost" can resolve to 127.0.0.1, where on
            // macOS another process's 127.0.0.1-only listener can hold the same port and take the connect.
            val client = TcpConnection.allocate()
            client.open(Dial("::1", server.port()))
            client.write { writeText(text) }.getOrElse { error("not written: $it") }
            client.close()

            assertEquals(text, serverReceived.awaitOrFail("the '::'-bound server to read the client's message"))

            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverAcceptsBothIPv4AndIPv6() =
        runTestNoTimeSkipping {
            if (!requireIPv6(IPv6SocketTests::class)) return@runTestNoTimeSkipping

            // The dual-stack wildcard is the subject, so this listener cannot move to 127.0.0.1. On macOS another process's
            // 127.0.0.1-only listener can hold the same port and take the IPv4 connect, so a round whose IPv4 client is never
            // heard is run again on a fresh port; a listener that is really deaf over IPv4 stays deaf, fails every round, and
            // fails the assertions below.
            var attempt = 0
            lateinit var server: PlatformTcpListener
            lateinit var serverJob: Job
            // One signal per accepted client, in accept order. The IPv6 client is opened only after
            // the IPv4 client's signal, so index 0 is the IPv4 client and index 1 the IPv6 one — the
            // test names which family it is asserting about without having to ask the socket.
            lateinit var handled: List<CompletableDeferred<String>>
            while (true) {
                attempt++
                server = PlatformTcpListener.allocate()
                val acceptedClientFlow = server.bind(BindTo.Ephemeral) // Default should use dual-stack
                val signals = List(2) { CompletableDeferred<String>() }.also { handled = it }
                serverJob =
                    launch(Dispatchers.Default) {
                        val next = signals.iterator()
                        acceptedClientFlow.collect { serverToClient ->
                            val received =
                                runCatching { serverToClient.closeAfter { serverToClient.readString() } }.getOrNull() ?: return@collect
                            if (!next.hasNext()) fail("the server accepted a third client; the test opens only two")
                            next.next().complete(received)
                        }
                    }

                // Connect using IPv4 localhost
                val client1 = TcpConnection.allocate()
                runCatching {
                    client1.open(Dial("127.0.0.1", server.port()))
                    client1.write { writeText("ipv4") }.getOrElse { error("not written: $it") }
                    client1.close()
                }
                if (withTimeoutOrNull(5.seconds.scaled) { handled[0].await() } != null || attempt == 3) break
                serverJob.cancel()
                server.close()
            }

            assertEquals(
                "ipv4",
                handled[0].awaitOrFail("the dual-stack server to handle the IPv4 client on 127.0.0.1"),
                "the dual-stack server did not read what the IPv4 client sent",
            )

            // ...and using IPv6 loopback, which is the half this test's name promises and only ever
            // claimed: before #518 it opened an IPv4 client and stopped there, so a server that was
            // silently IPv4-only would have passed it.
            val client2 = TcpConnection.allocate()
            client2.open(Dial("::1", server.port()))
            client2.write { writeText("ipv6") }.getOrElse { error("not written: $it") }
            client2.close()

            assertEquals(
                "ipv6",
                handled[1].awaitOrFail("the dual-stack server to handle the IPv6 client on ::1"),
                "the dual-stack server did not read what the IPv6 client sent",
            )

            server.close()
            serverJob.cancel()
        }
}

class ServerCancellationTests {
    @Test
    fun serverClosesQuickly() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val acceptedClientFlow = server.bindLoopback()

            val serverJob =
                launch(Dispatchers.Default) {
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
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val acceptedClientFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)

            // Server accepts connection but never sends data
            val serverJob =
                launch(Dispatchers.Default) {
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

            val client = TcpConnection.allocate()
            client.open(Dial("localhost", server.port()))

            // Wait for server to accept
            clientConnected.lockWithTimeout()

            // Start a read that will block (server isn't sending)
            val readJob =
                launch(Dispatchers.Default) {
                    try {
                        // Long timeout - we'll cancel before this fires
                        client.readBuffer(30.seconds)
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Expected when cancelled
                    } catch (_: SocketClosedException) {
                        // Also acceptable if socket was closed
                    } catch (_: SocketException) {
                        // May get this on some platforms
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
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val acceptedClientFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)

            // Server accepts connection but never reads data (causes write to block)
            val serverJob =
                launch(Dispatchers.Default) {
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

            val client = TcpConnection.allocate()
            client.open(Dial("localhost", server.port()))

            // Wait for server to accept
            clientConnected.lockWithTimeout()

            // Start a write that may block if buffer fills
            val writeJob =
                launch(Dispatchers.Default) {
                    try {
                        // Write lots of data to fill the buffer and block
                        val largeData = "x".repeat(1024 * 1024).toReadBuffer()
                        repeat(100) {
                            client.writeAvailable(largeData, 30.seconds)
                            largeData.resetForRead()
                        }
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Expected when cancelled
                    } catch (_: SocketClosedException) {
                        // Also acceptable
                    } catch (_: SocketException) {
                        // May get this on some platforms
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
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val acceptedClientFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    acceptedClientFlow.collect { serverToClient ->
                        try {
                            clientConnected.unlock()
                            delay(10.seconds)
                        } finally {
                            serverToClient.close()
                        }
                    }
                }

            val client = TcpConnection.allocate()
            client.open(Dial("localhost", server.port()))
            clientConnected.lockWithTimeout()

            // Allocate a buffer and start a read into it
            val buffer = BufferFactory.Default.allocate(1024.bytes)

            val readJob =
                launch(Dispatchers.Default) {
                    try {
                        client.readInto(buffer, 30.seconds)
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Expected
                    } catch (_: SocketClosedException) {
                        // Also acceptable
                    } catch (_: SocketException) {
                        // May get this on some platforms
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
        runTestNoTimeSkipping {
            // Run multiple connect-read-cancel cycles to verify no resource leaks
            repeat(3) {
                val server = PlatformTcpListener.allocate()
                val acceptedClientFlow = server.bindLoopback()
                val clientConnected = Mutex(locked = true)

                val serverJob =
                    launch(Dispatchers.Default) {
                        acceptedClientFlow.collect { serverToClient ->
                            try {
                                clientConnected.unlock()
                                delay(10.seconds)
                            } finally {
                                serverToClient.close()
                            }
                        }
                    }

                val client = TcpConnection.allocate()
                client.open(Dial("localhost", server.port()))
                clientConnected.lockWithTimeout()

                // Start and cancel a read
                val readJob =
                    launch(Dispatchers.Default) {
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
