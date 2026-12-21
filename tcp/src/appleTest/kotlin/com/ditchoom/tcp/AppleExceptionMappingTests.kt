package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.LossKind
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeDns
import com.ditchoom.tcp.nwhelpers.SocketErrorTypePosix
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EBADF
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.ECONNRESET
import platform.posix.EHOSTDOWN
import platform.posix.EHOSTUNREACH
import platform.posix.ENETUNREACH
import platform.posix.ENOMEM
import platform.posix.ENOTCONN
import platform.posix.EPIPE
import platform.posix.ETIMEDOUT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Unit tests for Apple NWSocketWrapper.mapSocketException().
 *
 * Tests the pure mapping logic from SocketErrorType + errno/status code → sealed SocketException subtypes. The shim formats a
 * POSIX failure as "POSIX error %d: strerror", a DNS one as "DNS error %d" and a TLS one as "TLS error %d" (`NWHelpers.def`), and
 * the code decides: each row here passes a text that names nothing, so only the code can pick the leaf.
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

    // ==================== TLS errors: by OSStatus, never by words in the text ====================

    private fun tls(
        status: Int,
        context: WhileDialing = WhileDialing.Not,
    ) = assertIs<TransportException>(NWSocketWrapper.mapSocketException(SocketErrorTypeTls, "TLS error $status", context, status)).failure

    @Test
    fun tlsError_peerHandshakeFail_mapsToHandshakeFailed() {
        assertIs<TlsFault.HandshakeFailed>(tls(-9824))
    }

    @Test
    fun tlsError_peerProtocolVersion_mapsToHandshakeFailed() {
        assertIs<TlsFault.HandshakeFailed>(tls(-9836))
    }

    @Test
    fun tlsError_anyOtherStatus_mapsToPlatform() {
        assertIs<TlsFault.Platform>(tls(-9806))
    }

    @Test
    fun tlsError_withNullMessage_mapsToPlatform() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeTls, null)
        assertIs<TlsFault.Platform>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun tlsError_aWordInTheTextDecidesNothing() {
        // Dead before: the text arms for "certificate" and "handshake" never matched the shim's "TLS error %d".
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeTls, "certificate handshake trust", WhileDialing.Not, -9806)
        assertIs<TlsFault.Platform>(assertIs<TransportException>(result).failure)
    }

    // ==================== POSIX errors: by Darwin errno ====================

    private fun posix(
        code: Int,
        context: WhileDialing = WhileDialing.Not,
        interfaceUse: InterfaceUse = InterfaceUse.Unrestricted,
    ) = assertIs<TransportException>(
        NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error $code: x", context, code, interfaceUse),
    ).failure

    @Test
    fun posixError_connectionRefused_mapsToRefused() {
        assertIs<TransportFailure.Connect.Refused>(posix(ECONNREFUSED, dialing))
    }

    @Test
    fun posixError_timedOut_atConnect_mapsToTimeoutPlatform() {
        assertIs<TransportFailure.Timeout.Platform>(posix(ETIMEDOUT, dialing))
    }

    // Rows X4, X5, X6 and X12 below feed the row's Darwin errno to the mapper (pinned): the conditions need a dead peer, a restricted
    // interface or a defunct socket, which a loopback test cannot make.

    @Test
    fun x4_timedOut_onAnEstablishedLink_isPeerUnanswered() {
        assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(posix(ETIMEDOUT)).kind)
    }

    @Test
    fun x5_theKeptIcmpErrnos_onAnEstablishedLink_arePeerUnanswered() {
        listOf(EHOSTUNREACH, ENETUNREACH, EHOSTDOWN).forEach { code ->
            assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(posix(code), "code $code").kind)
        }
    }

    @Test
    fun x6_ehostunreach_onARestrictedInterface_isInterfaceRestricted() {
        val denied = assertIs<TransportFailure.Connect.AccessDenied>(posix(EHOSTUNREACH, dialing, InterfaceUse.Restricted))
        assertEquals(NetworkAccess.InterfaceRestricted, denied.access)
        assertEquals(FailureFacts.Cause.Local, denied.cause)
    }

    @Test
    fun x6_ehostunreach_withNoRestrictionEvidence_isStillNoRoute() {
        assertIs<TransportFailure.Connect.HostUnreachable>(posix(EHOSTUNREACH, dialing))
    }

    @Test
    fun x12_ebadfFromADefunctSocket_isDestroyedByOs() {
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Closed.LinkLost>(posix(EBADF)).kind)
    }

    @Test
    fun posixError_connectionReset_mapsToConnectionReset() {
        assertIs<TransportFailure.Closed.ConnectionReset>(posix(ECONNRESET))
    }

    @Test
    fun posixError_connectionAborted_mapsToConnectionReset() {
        assertIs<TransportFailure.Closed.ConnectionReset>(posix(ECONNABORTED))
    }

    @Test
    fun posixError_brokenPipe_mapsToBrokenPipe() {
        assertIs<TransportFailure.Closed.BrokenPipe>(posix(EPIPE))
    }

    @Test
    fun posixError_notConnected_mapsToBrokenPipe() {
        assertIs<TransportFailure.Closed.BrokenPipe>(posix(ENOTCONN))
    }

    @Test
    fun posixError_networkUnreachable_mapsToNetworkUnreachable() {
        assertIs<TransportFailure.Connect.NetworkUnreachable>(posix(ENETUNREACH, dialing))
    }

    @Test
    fun posixError_noRouteToHost_mapsToHostUnreachable() {
        // Darwin's EHOSTUNREACH reads "No route to host": the old text arm looked for "host" and "unreachable" and fell to IoFault.Platform.
        assertIs<TransportFailure.Connect.HostUnreachable>(posix(EHOSTUNREACH, dialing))
    }

    @Test
    fun posixError_hostDown_mapsToHostUnreachable() {
        assertIs<TransportFailure.Connect.HostUnreachable>(posix(EHOSTDOWN, dialing))
    }

    @Test
    fun posixError_outOfMemory_whileDialing_mapsToConnectOutOfMemory() {
        assertIs<TransportFailure.Connect.OutOfMemory>(posix(ENOMEM, dialing))
    }

    @Test
    fun posixError_unlisted_mapsToIoPlatform() {
        assertIs<IoFault.Platform>(posix(99))
    }

    @Test
    fun posixError_nodenameTextDecidesNothing() {
        // Dead before: no Darwin strerror text says "nodename"; names fail in the DNS domain.
        val result =
            NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 8: nodename nor servname provided", dialing, 8)
        assertIs<IoFault.Platform>(assertIs<TransportException>(result).failure)
    }

    // ==================== Unknown errors ====================

    @Test
    fun unknownErrorType_mapsToSocketIOException() {
        val result = NWSocketWrapper.mapSocketException(99, "some unknown error")
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }
}
