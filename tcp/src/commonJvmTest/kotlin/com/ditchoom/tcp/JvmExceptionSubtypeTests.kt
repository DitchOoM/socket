package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.outcome.getOrElse
import com.ditchoom.io.write
import com.ditchoom.buffer.writeText
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.transport.SocketUnknownHostException
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * JVM-specific tests that strictly assert sealed exception subtypes.
 *
 * These tests know the exact JVM wrapping behavior and assert the specific
 * subtype, not just the parent sealed class. Each test catches ONE type.
 */
class JvmExceptionSubtypeTests {
    @Test
    fun connectionRefused_isSocketConnectionExceptionRefused() =
        runTestNoTimeSkipping {
            val port = REFUSED_PORT
            val ex =
                try {
                    // Windows retries a refused SYN before it reports the refusal (about 2 s), so the bound sits well past it.
                    val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(15.seconds))
                    socket.open(Dial("127.0.0.1", port))
                    socket.close()
                    fail("Should have thrown for connection refused")
                } catch (e: SocketConnectionException.Refused) {
                    e
                }
            assertIs<SocketConnectionException.Refused>(ex)
            assertTrue(ex.platform is PlatformDetail.Text, "the platform detail should be set")
        }

    @Test
    fun readAfterPeerClose_isEndOfStream() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val serverFlow = server.bindLoopback()
            val serverReady = Mutex(locked = true)

            val serverJob =
                launch(Dispatchers.Default) {
                    serverFlow.serveEach { serverClient ->
                        serverReady.unlock()
                        serverClient.write { writeText("data") }.getOrElse { error("not written: $it") }
                    }
                }

            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            serverReady.lockWithTimeout()

            client.readString(deadline = 2.seconds) // consume the sent data

            val ex =
                try {
                    client.readBuffer(2.seconds)
                    fail("Should have thrown")
                } catch (e: SocketClosedException) {
                    e
                }

            // On JVM, reading after graceful peer close produces EndOfStream
            assertIs<SocketClosedException.EndOfStream>(ex)

            client.close()
            server.close()
            serverJob.cancel()
        }

    @Test
    fun dnsFailure_hostnameIsPreserved() =
        runTestNoTimeSkipping {
            val ex =
                try {
                    val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                    socket.open(Dial("nonexistent.jvm.test.invalid", 80))
                    socket.close()
                    fail("Should have thrown")
                } catch (e: SocketUnknownHostException) {
                    e
                }
            assertIs<SocketUnknownHostException>(ex)
            assertTrue(
                ex.name.ascii == "nonexistent.jvm.test.invalid" || ex.message.contains("nonexistent.jvm.test.invalid"),
                "Hostname should be preserved, got: hostname=${ex.name}, message=${ex.message}",
            )
        }
}
