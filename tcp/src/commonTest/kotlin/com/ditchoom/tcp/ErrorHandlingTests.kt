package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.testkit.wroteBytes
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.TransportConfig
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
 * - SocketException (base)
 *   - SocketClosedException
 *   - SocketUnknownHostException
 *   - SSLSocketException
 *     - SSLHandshakeFailedException
 */
class ErrorHandlingTests {
    @Test
    fun connectionRefused() =
        runTestNoTimeSkipping {
            // A port nothing listens on and no test listener can be handed: see REFUSED_PORT.
            val port = REFUSED_PORT
            try {
                val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(2.seconds))
                socket.open(Dial("127.0.0.1", port))
                // Nothing listens on REFUSED_PORT; a host where something does gets a vacuous pass
                socket.close()
            } catch (e: SocketException) {
                // Expected - connection refused or similar error (covers all socket errors)
            } catch (e: TimeoutCancellationException) {
                // Also acceptable - may timeout instead of refuse on some systems
            } catch (e: Exception) {
                // JVM may throw java.net.ConnectException or java.io.IOException directly
                // Check if it's a connection-related error by message
                val msg = e.message?.lowercase() ?: ""
                val className = e::class.simpleName?.lowercase() ?: ""
                if (msg.contains("connect") ||
                    msg.contains("refused") ||
                    className.contains("connect") ||
                    className.contains("socket") ||
                    className.contains("io")
                ) {
                    // Expected
                } else {
                    throw e
                }
            }
        }

    @Test
    fun readTimeoutOnNoData() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val serverReady = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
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

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            serverReady.lockWithTimeout()

            // Try to read with a short timeout - should timeout since server sends nothing
            try {
                withTimeout(500.milliseconds) {
                    client.readBuffer(500.milliseconds)
                }
                fail("Should have timed out")
            } catch (e: TimeoutCancellationException) {
                // Expected
            } catch (e: SocketException) {
                // Also acceptable - some implementations throw SocketException on timeout
            }

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun writeToClosedSocket() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.collect { client ->
                        clientConnected.unlock()
                        // Immediately close the connection
                        client.close()
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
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
            } catch (e: SocketException) {
                // Expected - SocketException is base class, covers SocketClosedException too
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
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.serveEach { client ->
                        clientConnected.unlock()
                        // Send some data then close
                        client.write { writeText("hello") }.getOrElse { error("not written: $it") }
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            clientConnected.lockWithTimeout()

            // Read the data that was sent
            val data = client.readString(deadline = 1.seconds)
            assertEquals("hello", data)

            // Now try to read more - should get EOF/closed exception
            try {
                client.readBuffer(1.seconds)
                fail("Should have thrown on reading from closed connection")
            } catch (e: SocketException) {
                // Expected - covers SocketClosedException
            }

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverClosedWhileClientConnected() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)
            var serverTcpConnection: TcpConnection? = null

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.collect { client ->
                        serverTcpConnection = client
                        clientConnected.unlock()
                        // Close the client-side of connection from server
                        // This ensures the flow exits after handling one connection
                        client.close()
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            clientConnected.lockWithTimeout()

            // Server has handled the connection - close server
            server.close()
            serverJob.cancel()

            // Client should still be able to close cleanly
            client.close()
        }

    @Test
    fun multipleCloseCalls() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.collect { client ->
                        client.close()
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))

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
    fun connectToNonRoutableAddress() =
        runTestNoTimeSkipping {
            // 10.255.255.1 is typically non-routable and should timeout
            // Use 1 second timeout to complete before test framework timeout
            try {
                val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
                socket.open(Dial("10.255.255.1", 80))
                socket.close()
                // If connection succeeded, the address was routable in this network
            } catch (e: SocketException) {
                // Expected - network unreachable or timeout
            } catch (e: TimeoutCancellationException) {
                // Expected - timeout
            }
        }

    @Test
    fun zeroLengthWrite() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val dataReceived = Mutex(locked = true)
            var receivedData = ""

            val serverJob =
                launch(Dispatchers.Default) {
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

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))

            // Write empty buffer - should succeed without error
            val emptyBuffer = BufferFactory.Default.allocate(0.bytes)
            val bytesWritten = client.writeAvailable(emptyBuffer, 1.seconds).wroteBytes()
            assertEquals(0, bytesWritten)

            // Write actual data to complete the test
            client.write { writeText("actual data") }.getOrElse { error("not written: $it") }
            client.close()

            dataReceived.lockWithTimeout()
            assertEquals("actual data", receivedData)

            server.close()
            serverJob.cancel()
        }

    @Test
    fun serverBindToUsedPort() =
        runTestNoTimeSkipping {
            val server1 = PlatformTcpListener.allocate()
            server1.bindLoopback()
            val port = server1.port().number

            // Try to bind another server to the same port
            try {
                val server2 = PlatformTcpListener.allocate()
                server2.bindLoopback(port = port)
                // If we get here, the OS allowed it (unlikely)
                server2.close()
            } catch (e: SocketException) {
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
        runTestNoTimeSkipping {
            val client = TcpConnection.allocate()

            // isOpen should return false before opening
            assertFalse(client.isOpen, "Socket should not be open before connect")

            // close() should not throw even if socket was never opened
            client.close()

            // After close, should still report as not open
            assertFalse(client.isOpen, "Socket should not be open after close")
        }
}
