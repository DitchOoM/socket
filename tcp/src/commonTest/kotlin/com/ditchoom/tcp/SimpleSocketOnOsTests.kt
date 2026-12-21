package com.ditchoom.tcp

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

class SimpleSocketOnOsTests {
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
            assertIs<TransportFailure.Timeout>(assertIs<Unreachable>(why).why)
        }

    @Test
    fun invalidHost() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            // The .invalid TLD is reserved (RFC 2606) and never resolves.
            assertIs<Unreachable>(dialFailure("nonexistent.invalid", 80, TransportConfig.Default.leaked().withConnectTimeout(1.seconds)))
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
