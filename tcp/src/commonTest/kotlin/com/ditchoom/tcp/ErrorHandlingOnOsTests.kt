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
class ErrorHandlingOnOsTests {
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
            } catch (e: TransportException) {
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
    fun connectToNonRoutableAddress() =
        runTestNoTimeSkipping {
            // 10.255.255.1 is typically non-routable and should timeout
            // Use 1 second timeout to complete before test framework timeout
            try {
                val socket = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
                socket.open(Dial("10.255.255.1", 80))
                socket.close()
                // If connection succeeded, the address was routable in this network
            } catch (e: TransportException) {
                // Expected - network unreachable or timeout
            } catch (e: TimeoutCancellationException) {
                // Expected - timeout
            }
        }
}
