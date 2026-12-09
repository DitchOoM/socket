package com.ditchoom.socket.tcp

import com.ditchoom.data.readString
import com.ditchoom.data.writeString
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.SSLProtocolException
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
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
            ClientSocket
                .connect(
                    "www.google.com",
                    443,
                    (TransportConfig.Default.withNoDelay().withConnectTimeout(10.seconds)).withTls(TlsConfig.Default),
                ) {
                    val socket = this
                    assertTrue(socket.isOpen, "TLS socket should be open")
                    socket.writeString("GET / HTTP/1.1\r\nHost: www.google.com\r\nConnection: close\r\n\r\n")
                    val response = socket.readString(deadline = 5.seconds)
                    assertTrue(response.startsWith("HTTP/"), "Should receive HTTP response over TLS")
                }.orReturn { error("no connection: $it") }
        }

    @Test
    fun sslSocketExceptionContainsUsefulMessage() {
        // Verify SSLSocketException can be constructed with descriptive message
        val exception = SSLProtocolException("Failed to load CA certificates")
        val msg = exception.message
        assertTrue(msg != null && msg.contains("CA certificates"))
    }
}
