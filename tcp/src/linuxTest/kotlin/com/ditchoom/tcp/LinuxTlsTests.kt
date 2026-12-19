package com.ditchoom.tcp

import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.orThrow
import com.ditchoom.address.Dial
import com.ditchoom.io.write
import com.ditchoom.buffer.writeText
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.SSLProtocolException
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readString
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Linux-specific TLS tests.
 */
class LinuxTlsTests {
    @Test
    fun tlsConnectionRequiresCACertificates() =
        runTestNoTimeSkipping {
            // Verify that TLS connections work (implicitly tests CA loading succeeds)
            // If CA loading threw an exception, this test would fail
            connectTcp(
                Dial("www.google.com", 443),
                (
                    TransportConfig.Default
                        .leaked()
                        .withConnectTimeout(10.seconds)
                ),
                tls = TlsConfig.Default,
                options = TcpOptions.Default.withNoDelay(),
            ) {
                val socket = this
                assertTrue(socket.isOpen, "TLS socket should be open")
                socket.write { writeText("GET / HTTP/1.1\r\nHost: www.google.com\r\nConnection: close\r\n\r\n") }.orThrow()
                val response = socket.readString(deadline = 5.seconds)
                assertTrue(response.startsWith("HTTP/"), "Should receive HTTP response over TLS")
            }.orReturn { error("no connection: $it") }
        }

    @Test
    fun sslSocketExceptionContainsUsefulMessage() {
        // Verify SSLSocketException can be constructed with descriptive message
        val exception = SSLProtocolException(TlsFault.Platform(PlatformDetail.Text("Failed to load CA certificates")))
        val msg = exception.message
        assertTrue(msg != null && msg.contains("CA certificates"))
    }
}
