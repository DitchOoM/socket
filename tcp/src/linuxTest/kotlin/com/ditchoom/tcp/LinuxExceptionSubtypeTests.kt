package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketConnectionException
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
import kotlin.time.Duration.Companion.seconds

/**
 * Linux-specific tests that strictly assert sealed exception subtypes.
 *
 * Linux io_uring produces deterministic errno values, so we assert
 * the exact subtype for each error condition. Each test catches ONE type.
 */
class LinuxExceptionSubtypeTests {
    @Test
    fun connectionRefused_isRefused() =
        runTestNoTimeSkipping {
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
            assertTrue(ex.platformError != null, "platformError should be set on Linux")
        }

    @Test
    fun readAfterGracefulClose_isEndOfStream() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val serverReady = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.serveEach { serverClient ->
                        serverReady.unlock()
                        serverClient.writeString("data")
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            serverReady.lockWithTimeout()

            client.readString(deadline = 2.seconds)

            // On Linux, graceful close + read produces bytesRead == 0 → EndOfStream
            val ex =
                try {
                    client.readBuffer(2.seconds)
                    fail("Should have thrown")
                } catch (e: SocketClosedException) {
                    e
                }
            assertIs<SocketClosedException.EndOfStream>(ex)

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun writeAfterPeerReset_isConnectionResetOrBrokenPipe() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val clientConnected = Mutex(locked = true)
            val connectAnswered = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.serveEach { client ->
                        // A reset that arrives while the connect is still being answered fails the connect, not a write.
                        connectAnswered.lockWithTimeout()
                        // A graceful close would keep reading and dropping what we write for the goodbye's limit, so no write fails: the reset is the peer's end here.
                        client.abort()
                        clientConnected.unlock()
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            connectAnswered.unlock()
            clientConnected.lockWithTimeout()
            kotlinx.coroutines.delay(200)

            val ex =
                try {
                    repeat(200) {
                        client.writeAvailable(
                            "x".repeat(4096).toReadBuffer(),
                            1.seconds,
                        )
                        kotlinx.coroutines.delay(2)
                    }
                    fail("Should have thrown when writing to closed connection")
                } catch (e: SocketClosedException) {
                    e
                }

            // Linux io_uring maps ECONNRESET → ConnectionReset, EPIPE → BrokenPipe
            assertTrue(
                ex is SocketClosedException.ConnectionReset ||
                    ex is SocketClosedException.BrokenPipe,
                "Expected ConnectionReset or BrokenPipe, got: ${ex::class.simpleName}",
            )

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun dnsFailure_hostnamePreserved() =
        runTestNoTimeSkipping {
            val ex =
                try {
                    val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                    socket.open(
                        port = 80,
                        hostname = "nonexistent.linux.test.invalid",
                    )
                    socket.close()
                    fail("Should have thrown")
                } catch (e: SocketUnknownHostException) {
                    e
                }
            assertIs<SocketUnknownHostException>(ex)
            assertTrue(
                ex.hostname == "nonexistent.linux.test.invalid",
                "hostname should be preserved, got: ${ex.hostname}",
            )
        }
}
