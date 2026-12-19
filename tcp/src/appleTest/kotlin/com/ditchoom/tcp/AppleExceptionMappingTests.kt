package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeDns
import com.ditchoom.tcp.nwhelpers.SocketErrorTypePosix
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Unit tests for Apple NWSocketWrapper.mapSocketException().
 *
 * Tests the pure mapping logic from SocketErrorType + errorString → sealed SocketException subtypes.
 */
@OptIn(ExperimentalForeignApi::class)
class AppleExceptionMappingTests {
    private val dialing = WhileDialing.To(Dialed.Target(Dial("example.com", 80)))

    // ==================== DNS errors ====================

    @Test
    fun dnsError_mapsToSocketUnknownHostException() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeDns, "DNS error: nodomain", dialing)
        assertIs<TransportFailure.UnknownHost>(assertIs<TransportException>(result).failure)
        // The platform's own words are the cause's: the exception itself names the host and why it has no address.
        assertTrue(result.cause?.message?.contains("DNS error: nodomain") == true)
    }

    @Test
    fun dnsError_withNullMessage_mapsToSocketUnknownHostException() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeDns, null, dialing)
        assertIs<TransportFailure.UnknownHost>(assertIs<TransportException>(result).failure)
    }

    // ==================== TLS errors ====================

    @Test
    fun tlsError_handshake_mapsToSSLHandshakeFailedException() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeTls, "errSSLXCertChainInvalid: Invalid certificate chain")
        assertIs<TransportFailure.Tls>(assertIs<TransportException>(result).failure)
        assertTrue(result.message.contains("certificate"))
    }

    @Test
    fun tlsError_protocol_mapsToSSLProtocolException() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeTls, "errSSLProtocol: SSL protocol error")
        assertIs<TlsFault>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun tlsError_withNullMessage_mapsToSSLProtocolException() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeTls, null)
        assertIs<TlsFault>(assertIs<TransportException>(result).failure)
    }

    // ==================== POSIX errors ====================

    @Test
    fun posixError_connectionRefused_mapsToSocketConnectionRefusedException() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 111: Connection refused", dialing)
        assertIs<TransportFailure.Connect.Refused>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun posixError_timedOut_mapsToSocketTimeoutException() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 110: Connection timed out")
        assertIs<TransportFailure.Timeout>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun posixError_connectionReset_mapsToSocketClosedConnectionReset() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 104: Connection reset by peer")
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun posixError_brokenPipe_mapsToSocketClosedBrokenPipe() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 32: Broken pipe")
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun posixError_networkUnreachable_mapsToNetworkUnreachable() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 101: Network is unreachable", dialing)
        assertIs<TransportFailure.Connect.NetworkUnreachable>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun posixError_hostUnreachable_mapsToHostUnreachable() {
        val result =
            NWSocketWrapper.mapSocketException(
                SocketErrorTypePosix,
                "POSIX error 113: No route to host (Host is unreachable)",
                dialing,
            )
        assertIs<TransportFailure.Connect.HostUnreachable>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun posixError_generic_mapsToSocketIOException() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 99: Something else")
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }

    // ==================== POSIX DNS errors (macOS reports DNS failures as POSIX) ====================

    @Test
    fun posixError_nodename_mapsToSocketUnknownHostException() {
        val result =
            NWSocketWrapper.mapSocketException(
                SocketErrorTypePosix,
                "POSIX error 8: nodename nor servname provided, or not known",
                dialing,
            )
        assertIs<TransportFailure.UnknownHost>(assertIs<TransportException>(result).failure)
    }

    // ==================== Unknown errors ====================

    @Test
    fun unknownErrorType_mapsToSocketIOException() {
        val result = NWSocketWrapper.mapSocketException(99, "some unknown error")
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }

    // ==================== General ====================

    @Test
    fun posixError_notConnected_mapsToSocketClosedBrokenPipe() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 57: Socket is not connected")
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(result).failure)
    }

    // ==================== Fallback unreachable ====================

    @Test
    fun posixError_bareUnreachable_mapsToNetworkUnreachable() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 65: Destination unreachable", dialing)
        assertIs<TransportFailure.Connect.NetworkUnreachable>(assertIs<TransportException>(result).failure)
    }

    // ==================== Send error mapping (uses same mapSocketException path) ====================

    @Test
    fun posixError_epipe_mapsToSocketClosedBrokenPipe() {
        // Send errors now go through describe_nw_error → mapSocketException,
        // producing "POSIX error 32: Broken pipe" instead of raw domain/code.
        val result =
            NWSocketWrapper.mapSocketException(
                SocketErrorTypePosix,
                "POSIX error 32: Broken pipe",
            )
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun posixError_econnreset_macOS_mapsToConnectionReset() {
        val result =
            NWSocketWrapper.mapSocketException(
                SocketErrorTypePosix,
                "POSIX error 54: Connection reset by peer",
            )
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(result).failure)
    }
}
