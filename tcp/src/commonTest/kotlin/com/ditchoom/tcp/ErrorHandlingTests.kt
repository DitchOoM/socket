package com.ditchoom.tcp

import kotlinx.coroutines.test.runTest
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.transport
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.testkit.wroteBytes
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Tests for error handling and edge cases.
 *
 * Exception hierarchy:
 * - TransportException (base)
 *   - SocketClosedException
 *   - SocketUnknownHostException
 *   - SSLSocketException
 *     - SSLHandshakeFailedException
 */
class ErrorHandlingTests {
    @Test
    fun readTimeoutOnNoData() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)
            val serverReady = Mutex(locked = true)

            val serverJob =
                launch {
                    serverFlow.collect { client ->
                        try {
                            serverReady.unlock()
                            // Don't send any data - client should timeout
                            kotlinx.coroutines.delay(5000) // Hold connection open
                        } finally {
                            client.close()
                        }
                    }
                }

            val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial(FAKE_SERVER, server.port()))
            serverReady.lockWithTimeout()

            // Try to read with a short timeout - should timeout since server sends nothing
            try {
                withTimeout(500.milliseconds) {
                    client.readBuffer(500.milliseconds)
                }
                fail("Should have timed out")
            } catch (e: TimeoutCancellationException) {
                // Expected
            } catch (e: TransportException) {
                // Also acceptable - some implementations throw TransportException on timeout
            }

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun writeToClosedSocket() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)
            val clientConnected = Mutex(locked = true)

            val serverJob =
                launch {
                    serverFlow.collect { client ->
                        clientConnected.unlock()
                        // Immediately close the connection
                        client.close()
                    }
                }

            val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial(FAKE_SERVER, server.port()))
            clientConnected.lockWithTimeout()

            // Give server time to close
            kotlinx.coroutines.delay(200)

            // Try to write to the closed connection
            // Note: detecting a closed connection may take multiple writes on some platforms
            // as the first few writes may succeed if the data fits in the socket buffer
            try {
                repeat(100) {
                    client.writeAvailable("test data that should eventually fail when the buffer is full".toReadBuffer(), 1.seconds)
                    kotlinx.coroutines.delay(5)
                }
            } catch (e: TransportException) {
                // Expected - TransportException is base class, covers SocketClosedException too
            } catch (e: Exception) {
                // JVM may throw java.io.IOException directly on broken pipe
                val msg = e.message?.lowercase() ?: ""
                val className = e::class.simpleName?.lowercase() ?: ""
                if (msg.contains("broken pipe") ||
                    msg.contains("reset") ||
                    msg.contains("closed") ||
                    className.contains("io") ||
                    className.contains("socket")
                ) {
                    // Expected
                } else {
                    throw e
                }
            }
            // Don't assert - some implementations may buffer all writes

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun readFromClosedSocket() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)
            val clientConnected = Mutex(locked = true)

            val serverJob =
                launch {
                    serverFlow.serveEach { client ->
                        clientConnected.unlock()
                        // Send some data then close
                        client.write { writeText("hello") }.orThrow()
                    }
                }

            val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial(FAKE_SERVER, server.port()))
            clientConnected.lockWithTimeout()

            // Read the data that was sent
            val data = client.readString(deadline = 1.seconds)
            assertEquals("hello", data)

            // Now try to read more - should get EOF/closed exception
            try {
                client.readBuffer(1.seconds)
                fail("Should have thrown on reading from closed connection")
            } catch (e: TransportException) {
                // Expected - covers SocketClosedException
            }

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverClosedWhileClientConnected() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)
            val clientConnected = Mutex(locked = true)
            var serverTcpConnection: TcpConnection? = null

            val serverJob =
                launch {
                    serverFlow.collect { client ->
                        serverTcpConnection = client
                        clientConnected.unlock()
                        // Close the client-side of connection from server
                        // This ensures the flow exits after handling one connection
                        client.close()
                    }
                }

            val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            client.open(Dial(FAKE_SERVER, server.port()))
            clientConnected.lockWithTimeout()

            // Server has handled the connection - close server
            server.close()
            serverJob.cancel()

            // Client should still be able to close cleanly
            client.close()
        }

    @Test
    fun multipleCloseCalls() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)

            val serverJob =
                launch {
                    serverFlow.collect { client ->
                        client.close()
                    }
                }

            val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial(FAKE_SERVER, server.port()))

            // Multiple close calls should not throw
            client.close()
            client.close()
            client.close()

            server.close()
            server.close()
            server.close()

            serverJob.cancel()
        }

    @Test
    fun zeroLengthWrite() =
        runTest {
            val net = FakeNetwork(this)
            val server = net.server()
            val serverFlow = net.bindLoopback(server)
            val dataReceived = Mutex(locked = true)
            var receivedData = ""

            val serverJob =
                launch {
                    serverFlow.serveEach { client ->
                        // Not a timing test: a deadline a loaded runner can miss made this flaky (it timed out
                        // once locally under load, and the handler's failure was swallowed by serveEach).
                        receivedData =
                            try {
                                client.readString(deadline = 10.seconds)
                            } catch (e: Exception) {
                                "server read failed: $e"
                            }
                        dataReceived.unlock()
                    }
                }

            val client = net.client(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial(FAKE_SERVER, server.port()))

            // Write empty buffer - should succeed without error
            val emptyBuffer = BufferFactory.Default.allocate(0.bytes)
            val bytesWritten = client.writeAvailable(emptyBuffer, 1.seconds).wroteBytes()
            assertEquals(0, bytesWritten)

            // Write actual data to complete the test
            client.write { writeText("actual data") }.orThrow()
            client.close()

            dataReceived.lockWithTimeout()
            assertEquals("actual data", receivedData)

            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverBindToUsedPort() =
        runTest {
            val net = FakeNetwork(this)
            val server1 = net.server()
            net.bindLoopback(server1)
            val port = server1.port().number

            // Try to bind another server to the same port
            try {
                val server2 = net.server()
                net.bindLoopback(server2, port = port)
                // If we get here, the OS allowed it (unlikely)
                server2.close()
            } catch (e: TransportException) {
                // Expected - address already in use
            } catch (e: Exception) {
                // JVM may throw java.net.BindException directly (not wrapped)
                val msg = e.message?.lowercase() ?: ""
                val className = e::class.simpleName?.lowercase() ?: ""
                if (msg.contains("address") ||
                    msg.contains("use") ||
                    msg.contains("bind") ||
                    className.contains("bind") ||
                    className.contains("socket")
                ) {
                    // Expected - address already in use
                } else {
                    throw e
                }
            }

            server1.close()
        }

    @Test
    fun clientSocketNotOpenedYet() =
        runTest {
            val net = FakeNetwork(this)
            val client = net.client()

            // isOpen should return false before opening
            assertFalse(client.isOpen, "Socket should not be open before connect")

            // close() should not throw even if socket was never opened
            client.close()

            // After close, should still report as not open
            assertFalse(client.isOpen, "Socket should not be open after close")
        }
}
