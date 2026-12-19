package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.transport.SocketTimeoutException
import com.ditchoom.transport.SocketUnknownHostException
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readString
import com.ditchoom.transport.writeString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests for Node.js socket error wrapping via [wrapNodeError].
 *
 * Exercises the full error path through actual socket operations on Node.js.
 * Each test catches ONE sealed exception type.
 */
class WrapNodeErrorTests {
    @Test
    fun dnsFailure_producesSocketUnknownHostException() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val ex =
                try {
                    val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                    socket.open(
                        port = 80,
                        hostname = "this.host.does.not.exist.invalid",
                    )
                    socket.close()
                    fail("Should have thrown for invalid hostname")
                } catch (e: SocketUnknownHostException) {
                    e
                }
            assertIs<SocketUnknownHostException>(ex)
            assertTrue(ex.message.isNotBlank())
        }

    @Test
    fun connectionRefused_producesSocketConnectionRefused() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val port = REFUSED_PORT
            val ex =
                try {
                    val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(2.seconds))
                    socket.open(port = port, hostname = "127.0.0.1")
                    socket.close()
                    fail("Should have thrown for connection refused")
                } catch (e: SocketConnectionException.Refused) {
                    e
                }
            assertIs<SocketConnectionException.Refused>(ex)
        }

    @Test
    fun readFromClosedSocket_producesSocketClosedException() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping

            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val serverReady = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.serveEach { serverClient ->
                        serverReady.unlock()
                        serverClient.writeString("hi")
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            serverReady.lockWithTimeout()

            val data = client.readString(deadline = 2.seconds)
            assertTrue(data == "hi")

            val ex =
                try {
                    client.readBuffer(2.seconds)
                    fail("Should have thrown")
                } catch (e: SocketClosedException) {
                    e
                }
            assertIs<SocketClosedException>(ex)

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun writeToClosedSocket_producesSocketClosedException() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping

            // The server's close keeps the connection while it drops what the client still sends (a reset would cost the client's
            // peer its data): the connection is gone once the goodbye limit, which is the write policy here, has passed.
            val server = PlatformTcpListener.allocate(TransportConfig.Default.leaked().withWritePolicy(Deadline.Within(50.milliseconds)))
            val serverFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.serveEach { client ->
                        clientConnected.unlock()
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            clientConnected.lockWithTimeout()
            kotlinx.coroutines.delay(200)

            val ex =
                try {
                    repeat(100) {
                        client.writeAvailable(
                            "x".repeat(8192).toReadBuffer(),
                            1.seconds,
                        )
                        kotlinx.coroutines.delay(5)
                    }
                    fail("Should have thrown when writing to closed connection")
                } catch (e: SocketClosedException) {
                    e
                }
            assertIs<SocketClosedException>(ex)

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun connectionTimeout_producesSocketTimeoutException() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val ex =
                try {
                    val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
                    socket.open(port = 80, hostname = "10.255.255.1")
                    socket.close()
                    fail("Should have thrown")
                } catch (e: SocketTimeoutException) {
                    e
                } catch (e: SocketConnectionException) {
                    // Some environments route 10.255.255.1 and get immediate failure
                    return@runTestNoTimeSkipping
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    // Coroutine-level timeout may fire before socket-level timeout
                    return@runTestNoTimeSkipping
                }
            assertIs<SocketTimeoutException>(ex)
            assertTrue(ex.message.isNotBlank())
        }
}
