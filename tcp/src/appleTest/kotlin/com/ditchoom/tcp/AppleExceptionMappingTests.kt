package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeDns
import com.ditchoom.tcp.nwhelpers.SocketErrorTypePosix
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EACCES
import platform.posix.EADDRINUSE
import platform.posix.EADDRNOTAVAIL
import platform.posix.EAFNOSUPPORT
import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.ECONNRESET
import platform.posix.EHOSTDOWN
import platform.posix.EHOSTUNREACH
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.EMSGSIZE
import platform.posix.ENETDOWN
import platform.posix.ENETUNREACH
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.ENOTCONN
import platform.posix.EPERM
import platform.posix.EPIPE
import platform.posix.EPROTO
import platform.posix.ESHUTDOWN
import platform.posix.ETIME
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
        context: WhileDialing = WhileDialing.Not(SocketOperation.Read),
    ) = assertIs<TransportException>(NWSocketWrapper.mapSocketException(SocketErrorTypeTls, "TLS error $status", context, status)).failure

    /** Every status Security.framework raises for an alert it received names that alert's number, and the table's advice follows. */
    @Test
    fun tlsError_aPeerAlertStatusNamesTheAlertAndItsAdvice() {
        val statuses =
            mapOf(
                -9824 to (40 to Retry.NotAsIs), // errSSLPeerHandshakeFail
                -9826 to (43 to Retry.NotAsIs), // errSSLPeerUnsupportedCert
                -9828 to (45 to Retry.NotAsIs), // errSSLPeerCertExpired
                -9831 to (48 to Retry.NotAsIs), // errSSLPeerUnknownCA
                -9836 to (70 to Retry.NotAsIs), // errSSLPeerProtocolVersion
                -9838 to (80 to Retry.Soon), // errSSLPeerInternalError
            )
        for ((status, expected) in statuses) {
            val fault = assertIs<TlsFault.RefusedByPeer>(tls(status, dialing), "status $status")
            assertEquals(TlsAlert(expected.first), fault.alert, "status $status")
            assertEquals<Retry>(expected.second, fault.kind.retry, "status $status")
        }
    }

    /** Every status of the chain check, in a dial whose own check refused nothing, is no verdict on the server. */
    @Test
    fun tlsError_aTrustStatusWithoutARefusalOfOursIsAFailedHandshake() {
        for (status in SEC_TRUST_REFUSALS) {
            val failed = tls(status, dialing)
            assertIs<TlsFault.HandshakeFailed>(failed, "status $status")
            assertEquals<Retry>(Retry.Soon, failed.kind.retry, "status $status")
        }
    }

    /** On an open connection the check is long done: errSSLBadCert is the peer's bad_certificate, and the platform names no number. */
    @Test
    fun tlsError_badCertOnAnOpenConnectionIsThePeersRefusal() {
        for ((site, phase) in listOf(SocketOperation.Read to TlsIoPhase.Read, SocketOperation.Write to TlsIoPhase.Write)) {
            val fault = assertIs<TlsFault.RefusedByPeerAs>(tls(-9808, WhileDialing.Not(site)))
            assertEquals(listOf(TlsAlert(42)), fault.oneOf)
            assertEquals(phase, fault.phase)
            assertEquals<Retry>(Retry.NotAsIs, fault.kind.retry)
        }
    }

    /** One status for two alerts: neither is claimed. A write's failure is a write's. */
    @Test
    fun tlsError_certUnknownMayBeCertificateRequired() {
        val fault = assertIs<TlsFault.RefusedByPeerAs>(tls(-9829, WhileDialing.Not(SocketOperation.Write)))
        assertEquals(listOf(TlsAlert(46), TlsAlert(116)), fault.oneOf)
        assertEquals(TlsIoPhase.Write, fault.phase)
        val badCert = assertIs<TlsFault.RefusedByPeerAs>(tls(-9825, WhileDialing.Not(SocketOperation.Read)))
        assertEquals(listOf(TlsAlert(42), TlsAlert(46)), badCert.oneOf)
    }

    @Test
    fun tlsError_anyOtherStatus_mapsToPlatform() {
        assertIs<TlsFault.Platform>(tls(-9806))
    }

    @Test
    fun tlsError_withNullMessage_mapsToPlatform() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeTls, null, WhileDialing.Not(SocketOperation.Read))
        assertIs<TlsFault.Platform>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun tlsError_aWordInTheTextDecidesNothing() {
        // Dead before: the text arms for "certificate" and "handshake" never matched the shim's "TLS error %d".
        val result =
            NWSocketWrapper.mapSocketException(
                SocketErrorTypeTls,
                "certificate handshake trust",
                WhileDialing.Not(SocketOperation.Read),
                -9806,
            )
        assertIs<TlsFault.Platform>(assertIs<TransportException>(result).failure)
    }

    // ==================== POSIX errors: by Darwin errno ====================

    private fun posix(
        code: Int,
        context: WhileDialing = WhileDialing.Not(SocketOperation.Read),
    ) = assertIs<TransportException>(
        NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error $code: x", context, code),
    ).failure

    @Test
    fun posixError_connectionRefused_mapsToRefused() {
        assertIs<TransportFailure.Connect.Refused>(posix(ECONNREFUSED, dialing))
    }

    @Test
    fun posixError_timedOut_atConnect_mapsToOsTimedOut() {
        assertIs<TransportFailure.Connect.OsTimedOut>(posix(ETIMEDOUT, dialing))
    }

    // Rows X4, X5, X6 and X12 below feed the row's Darwin errno to the mapper (pinned): the conditions need a dead peer or a
    // defunct socket, which a loopback test cannot make. X6: Network.framework gives no evidence of a restricted interface, so
    // a connect's EHOSTUNREACH is a missing route.

    @Test
    fun x4_timedOut_onAnEstablishedLink_isPeerUnanswered() {
        assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(posix(ETIMEDOUT)).why)
    }

    @Test
    fun x5_theKeptIcmpErrnos_onAnEstablishedLink_arePeerUnanswered() {
        listOf(EHOSTUNREACH, ENETUNREACH, EHOSTDOWN).forEach { code ->
            assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(posix(code), "code $code").why)
        }
    }

    @Test
    fun x6_ehostunreach_atConnect_isNoRoute_neverAnInterfaceRefusal() {
        assertIs<TransportFailure.Connect.HostUnreachable>(posix(EHOSTUNREACH, dialing))
    }

    @Test
    fun x12_ebadfFromADefunctSocket_isDestroyedByOs() {
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Closed.LinkLost>(posix(EBADF)).why)
    }

    @Test
    fun x12_ebadfAtConnect_isTheOsDestroyingTheSocketWhileConnecting() {
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Connect.LinkLost>(posix(EBADF, dialing)).why)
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

    /**
     * ENETDOWN is this device's own network. Assumption, to be tried on a phone: ENETDOWN is what Network.framework says at a connect in
     * airplane mode. That the number is mapped so is proven here; that this is the number of airplane mode is not.
     */
    @Test
    fun posixError_networkDown_isThisDevicesNetwork() {
        assertIs<TransportFailure.Connect.NetworkUnreachable>(posix(ENETDOWN, dialing))
        assertEquals(LossKind.NetworkGone, assertIs<TransportFailure.Closed.LinkLost>(posix(ENETDOWN)).why)
    }

    @Test
    fun posixError_notPermittedAtConnect_isTheSystemsPolicyAsOnLinux() {
        for (errno in listOf(EACCES, EPERM)) {
            val denied = assertIs<TransportFailure.Connect.AccessDenied>(posix(errno, dialing), "errno $errno")
            assertEquals(NetworkAccess.SystemPolicy, denied.access)
        }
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
        for (errno in listOf(ENOMEM, ENOBUFS)) {
            assertEquals<FailureKind>(FailureKind.busy, assertIs<TransportFailure.Connect.OutOfMemory>(posix(errno, dialing)).kind)
            assertIs<TransportFailure.Resource.OutOfMemory>(posix(errno, binding))
        }
    }

    @Test
    fun posixError_unlisted_mapsToIoPlatform() {
        assertIs<IoFault.Unmapped>(posix(99))
    }

    @Test
    fun posixError_nodenameTextDecidesNothing() {
        // Dead before: no Darwin strerror text says "nodename"; names fail in the DNS domain.
        val result =
            NWSocketWrapper.mapSocketException(SocketErrorTypePosix, "POSIX error 8: nodename nor servname provided", dialing, 8)
        assertIs<IoFault.Unmapped>(assertIs<TransportException>(result).failure)
    }

    // ==================== Unknown errors ====================

    @Test
    fun unknownErrorType_isUnmappedWithTheDomainAndCodeKept() {
        val result = NWSocketWrapper.mapSocketException(99, "some unknown error", WhileDialing.Not(SocketOperation.Read), 7)
        assertEquals(PlatformCode.Nw(99, 7), assertIs<IoFault.Unmapped>(assertIs<TransportException>(result).failure).code)
    }

    // ==================== The new leaves, row by row (platform-error-map-2026-12-20 section 11.3, A-rows and X-rows) ====================

    private val at8080 = LocalPort.At(Port(8080))
    private val binding = WhileDialing.Binding(at8080)
    private val reading = WhileDialing.Not(SocketOperation.Read)

    @Test
    fun x4_theSystemGivingUpAtAConnectIsOsTimedOutAndItsFactsAreTheNetworks() {
        val leaf = assertIs<TransportFailure.Connect.OsTimedOut>(posix(ETIMEDOUT, dialing))
        assertEquals<FailureKind>(FailureKind.noConnection, leaf.kind)
    }

    @Test
    fun x9_theBindErrnosAtAListenAreTheListenLeaves() {
        assertEquals(at8080, assertIs<TransportFailure.Listen.AddressInUse>(posix(EADDRINUSE, binding)).port)
        assertIs<TransportFailure.Listen.AddressNotLocal>(posix(EADDRNOTAVAIL, binding))
        assertEquals(at8080, assertIs<TransportFailure.Listen.PermissionDenied>(posix(EACCES, binding)).port)
    }

    @Test
    fun x9_theSameErrnosOutsideABindAreNotTheListenLeaves() {
        assertIs<TransportFailure.Connect.NoLocalPort>(posix(EADDRNOTAVAIL, dialing))
        assertEquals(PlatformCode.Errno(EADDRINUSE), assertIs<IoFault.Unmapped>(posix(EADDRINUSE, reading)).code)
        assertEquals(PlatformCode.Errno(EADDRINUSE), assertIs<IoFault.Unmapped>(posix(EADDRINUSE, dialing)).code)
    }

    /** Darwin's word for a connect of a socket to itself. */
    @Test
    fun einvalOfAConnectToItselfIsARefusal() {
        for (address in listOf("127.0.0.1", "::1", "localhost")) {
            assertIs<TransportFailure.Connect.Refused>(posix(EINVAL, WhileDialing.To(Dialed.Target(Dial(address, 50_000)))), address)
        }
    }

    @Test
    fun a15_a16_theArgumentsAndStatesOfOurOwnCallAreCallRejected() {
        listOf(EAFNOSUPPORT, EINVAL, EMSGSIZE).forEach {
            val rejected = assertIs<IoFault.CallRejected>(posix(it, dialing), "errno $it")
            assertEquals(PlatformCode.Errno(it), rejected.code)
            assertEquals(SocketOperation.Connect, rejected.operation)
        }
        assertIs<IoFault.CallRejected>(posix(EBADF, binding))
    }

    @Test
    fun x1_aRefusalOnACallThatIsNoConnectIsCallRejected() {
        assertIs<IoFault.CallRejected>(posix(ECONNREFUSED, reading))
    }

    @Test
    fun theErrnosNoRowNamesAreUnmappedAtTheirSiteWithTheErrnoKept() {
        // ETIME 101 (T4), EPROTO, ESHUTDOWN, EAGAIN, EINTR (A21): kept raw.
        listOf(ETIME, EPROTO, ESHUTDOWN, EAGAIN, EINTR).forEach {
            val unmapped = assertIs<IoFault.Unmapped>(posix(it), "errno $it")
            assertEquals(PlatformCode.Errno(it), unmapped.code)
            assertEquals(SocketOperation.Read, unmapped.site)
            assertEquals<FailureKind>(FailureKind.unexpected, unmapped.kind)
            assertEquals<Retry>(Retry.NotAsIs, unmapped.kind.retry)
        }
    }

    @Test
    fun aDnsOrOtherDomainFailureOutsideADialIsUnmappedWithTheNwCodeKept() {
        val dns = NWSocketWrapper.mapSocketException(SocketErrorTypeDns, "DNS error -65554", reading, -65554)
        assertEquals(
            PlatformCode.Nw(SocketErrorTypeDns, -65554),
            assertIs<IoFault.Unmapped>(assertIs<TransportException>(dns).failure).code,
        )
        val other = NWSocketWrapper.mapSocketException(4, "Network error", binding, 3)
        val unmapped = assertIs<IoFault.Unmapped>(assertIs<TransportException>(other).failure)
        assertEquals(PlatformCode.Nw(4, 3), unmapped.code)
        assertEquals(SocketOperation.Listen, unmapped.site)
    }

    @Test
    fun aDnsFailureAtADialKeepsTheNwCodeOnItsCause() {
        val result = NWSocketWrapper.mapSocketException(SocketErrorTypeDns, "DNS error -65554", dialing, -65554)
        assertIs<TransportFailure.UnknownHost.ResolveFailed>(assertIs<TransportException>(result).failure)
        val cause = assertIs<IoFault.Unmapped>(assertIs<TransportException>(result.cause).failure)
        assertEquals(PlatformCode.Nw(SocketErrorTypeDns, -65554), cause.code)
    }
}
