package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.ResolveFailure
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Unit tests for [wrapNodeError] — the centralized Node.js → SocketException mapping.
 *
 * Tests every branch with synthetic Node.js error objects, no network I/O needed.
 * Mirrors WrapJvmExceptionTests (JVM) and AppleExceptionMappingTests (Apple).
 */
class WrapNodeErrorMappingTests {
    private val dialing = WhileDialing.To(Dialed.Target(Dial("example.com", 80)))

    // Helper to create a Node.js-style error object with a code property
    private fun nodeError(
        code: String,
        message: String = "Error: $code",
    ): dynamic {
        val err = js("({})")
        err.code = code
        err.message = message
        // toString() returns the message
        err.toString = js("(function() { return this.message; })")
        return err
    }

    private fun nodeErrorNoCode(message: String): dynamic {
        val err = js("({})")
        err.message = message
        err.toString = js("(function() { return this.message; })")
        return err
    }

    // ==================== ECONNREFUSED ====================

    @Test
    fun econnrefused_mapsToSocketConnectionRefused() {
        val result = wrapNodeError(nodeError("ECONNREFUSED", "connect ECONNREFUSED 127.0.0.1:8080"), dialing)
        assertIs<TransportFailure.Connect.Refused>(assertIs<TransportException>(result).failure)
    }

    // ==================== ETIMEDOUT ====================

    @Test
    fun etimedout_atConnect_isTheSystemGivingUp() {
        val result = wrapNodeError(nodeError("ETIMEDOUT", "connect ETIMEDOUT 10.0.0.1:443"), dialing)
        assertIs<TransportFailure.Connect.OsTimedOut>(assertIs<TransportException>(result).failure)
    }

    // N5b, N6 and N22 feed the libuv code to the mapper (pinned): the conditions need a dead peer or a netd, which a loopback test cannot make.

    @Test
    fun n5b_etimedoutOnReadOrWrite_isPeerUnanswered() {
        val result = wrapNodeError(nodeError("ETIMEDOUT", "read ETIMEDOUT"), WhileDialing.Not(SocketOperation.Read))
        assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(assertIs<TransportException>(result).failure).why)
    }

    @Test
    fun n6_theKeptIcmpCodesOnReadOrWrite_arePeerUnanswered() {
        listOf("ENETUNREACH", "EHOSTUNREACH", "EHOSTDOWN").forEach { code ->
            val result = wrapNodeError(nodeError(code, "write $code"), WhileDialing.Not(SocketOperation.Read))
            assertEquals(
                LossKind.PeerUnanswered,
                assertIs<TransportFailure.Closed.LinkLost>(assertIs<TransportException>(result).failure).why,
                code,
            )
        }
    }

    @Test
    fun n22_econnabortedOnReadOrWrite_isDestroyedByOsOnEveryHost() {
        val result = wrapNodeError(nodeError("ECONNABORTED", "read ECONNABORTED"), WhileDialing.Not(SocketOperation.Read))
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Closed.LinkLost>(assertIs<TransportException>(result).failure).why)
    }

    @Test
    fun n22_econnabortedAtConnect_isTheOsDestroyingTheSocketWhileConnectingOnEveryHost() {
        val dialing = WhileDialing.To(Dialed.Target(Dial("example.com", 80)))
        val result = wrapNodeError(nodeError("ECONNABORTED", "connect ECONNABORTED"), dialing)
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Connect.LinkLost>(assertIs<TransportException>(result).failure).why)
    }

    // ==================== ECONNRESET ====================

    @Test
    fun econnreset_mapsToConnectionReset() {
        val result = wrapNodeError(nodeError("ECONNRESET", "read ECONNRESET"), WhileDialing.Not(SocketOperation.Read))
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(result).failure)
    }

    // ==================== EPIPE ====================

    @Test
    fun epipe_mapsToBrokenPipe() {
        val result = wrapNodeError(nodeError("EPIPE", "write EPIPE"), WhileDialing.Not(SocketOperation.Read))
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(result).failure)
    }

    // ==================== ENETUNREACH ====================

    @Test
    fun enetdown_isThisDevicesNetwork() {
        val dialed = assertIs<TransportException>(wrapNodeError(nodeError("ENETDOWN", "connect ENETDOWN 192.0.2.1:80"), dialing)).failure
        assertIs<TransportFailure.Connect.NetworkUnreachable>(dialed)
        val read = wrapNodeError(nodeError("ENETDOWN", "read ENETDOWN"), WhileDialing.Not(SocketOperation.Read))
        assertEquals(LossKind.NetworkGone, assertIs<TransportFailure.Closed.LinkLost>(assertIs<TransportException>(read).failure).why)
    }

    @Test
    fun enetunreach_mapsToNetworkUnreachable() {
        val result = wrapNodeError(nodeError("ENETUNREACH", "connect ENETUNREACH 192.0.2.1:80"), dialing)
        assertIs<TransportFailure.Connect.NetworkUnreachable>(assertIs<TransportException>(result).failure)
    }

    // ==================== EHOSTUNREACH ====================

    @Test
    fun ehostunreach_mapsToHostUnreachable() {
        val result = wrapNodeError(nodeError("EHOSTUNREACH", "connect EHOSTUNREACH 198.51.100.1:80"), dialing)
        assertIs<TransportFailure.Connect.HostUnreachable>(assertIs<TransportException>(result).failure)
    }

    // ==================== TLS errors ====================

    @Test
    fun errTls_mapsToSSLProtocolException() {
        val result = wrapNodeError(nodeErrorNoCode("ERR_TLS_CERT_ALTNAME_INVALID"), WhileDialing.Not(SocketOperation.Read))
        assertIs<TlsFault>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun sslError_mapsToSSLProtocolException() {
        val result =
            wrapNodeError(
                nodeErrorNoCode("SSL routines:ssl3_get_record:wrong version number"),
                WhileDialing.Not(SocketOperation.Read),
            )
        assertIs<TlsFault>(assertIs<TransportException>(result).failure)
    }

    // ==================== Fallback ====================

    @Test
    fun unknownError_mapsToSocketIOException() {
        val result = wrapNodeError(nodeErrorNoCode("something unexpected"), WhileDialing.Not(SocketOperation.Read))
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun errorWithUnknownCode_mapsToSocketIOException() {
        val result = wrapNodeError(nodeError("ENOENT", "ENOENT: no such file"), WhileDialing.Not(SocketOperation.Read))
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }

    // ==================== General (no direct mapping — tested via integration) ====================

    @Test
    fun closedSocketRead_errorWithNoCode_mapsToSocketIOException() {
        // wrapNodeError has no explicit "General" path — unknown errors become SocketIOException
        // SocketClosedException.General is produced by the read/write paths in NodeSocketClient,
        // not by wrapNodeError. This test documents that wrapNodeError's fallback is SocketIOException.
        val result = wrapNodeError(nodeErrorNoCode("channel closed"), WhileDialing.Not(SocketOperation.Read))
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }

    // ==================== The new leaves, row by row (platform-error-map-2026-12-20 section 11.6, N-rows) ====================

    private val at8080 = LocalPort.At(Port(8080))
    private val binding = WhileDialing.Binding(at8080)
    private val reading = WhileDialing.Not(SocketOperation.Read)

    private fun failureOf(
        code: String,
        context: WhileDialing,
        host: NodeHost = NodeHost.Other,
    ) = assertIs<TransportException>(wrapNodeError(nodeError(code, "$code message"), context, host = host)).failure

    @Test
    fun n13_theListenErrorsAreTheListenLeaves() {
        assertEquals(at8080, assertIs<TransportFailure.Listen.AddressInUse>(failureOf("EADDRINUSE", binding)).port)
        assertIs<TransportFailure.Listen.AddressNotLocal>(failureOf("EADDRNOTAVAIL", binding))
        assertEquals(at8080, assertIs<TransportFailure.Listen.PermissionDenied>(failureOf("EACCES", binding)).port)
    }

    @Test
    fun theSameCodesOutsideAListenAreNotTheListenLeaves() {
        assertIs<TransportFailure.Connect.NoLocalPort>(failureOf("EADDRNOTAVAIL", dialing))
        assertEquals(PlatformCode.Node.Code("EADDRINUSE"), assertIs<IoFault.Unmapped>(failureOf("EADDRINUSE", dialing)).code)
        for (code in listOf("EACCES", "EPERM")) {
            assertEquals(NetworkAccess.SystemPolicy, assertIs<TransportFailure.Connect.AccessDenied>(failureOf(code, dialing), code).access)
        }
    }

    @Test
    fun n1_aRefusalOutsideAConnectIsACallRejected() {
        assertEquals(PlatformCode.Node.Code("ECONNREFUSED"), assertIs<IoFault.CallRejected>(failureOf("ECONNREFUSED", reading)).code)
    }

    /** macOS's word for a connect of a socket to itself. */
    @Test
    fun einvalOfAMacsConnectToItselfIsARefusal() {
        val itself = WhileDialing.To(Dialed.Target(Dial("127.0.0.1", 50_000)))
        assertIs<TransportFailure.Connect.Refused>(failureOf("EINVAL", itself, NodeHost.Mac))
        assertIs<IoFault.CallRejected>(failureOf("EINVAL", itself, NodeHost.Other))
        assertIs<IoFault.CallRejected>(failureOf("EINVAL", dialing, NodeHost.Mac))
        assertIs<IoFault.CallRejected>(failureOf("EINVAL", reading, NodeHost.Mac))
    }

    @Test
    fun n17_theCodesOfACallTheLibraryMadeWronglyAreCallRejected() {
        listOf(
            "EBADF",
            "EFAULT",
            "EINVAL",
            "ENOTSOCK",
            "EAFNOSUPPORT",
            "EDESTADDRREQ",
            "EISCONN",
            "EALREADY",
            "EPROTOTYPE",
            "EPROTONOSUPPORT",
            "ENOPROTOOPT",
            "EMSGSIZE",
        ).forEach { code ->
            val rejected = assertIs<IoFault.CallRejected>(failureOf(code, reading), code)
            assertEquals(PlatformCode.Node.Code(code), rejected.code)
            assertEquals(SocketOperation.Read, rejected.operation)
        }
    }

    @Test
    fun n9_n16_n19_n21_theCodesNoRowNamesAreUnmappedWithTheCodeKept() {
        listOf("ERR_SOCKET_CONNECTION_TIMEOUT", "UNKNOWN", "ENOENT", "EAI_FAIL").forEach { code ->
            val unmapped = assertIs<IoFault.Unmapped>(failureOf(code, reading), code)
            assertEquals(PlatformCode.Node.Code(code), unmapped.code)
            assertEquals<FailureKind>(FailureKind.unexpected, unmapped.kind)
            assertEquals<Retry>(Retry.NotAsIs, unmapped.kind.retry)
        }
        // A missing code is NoCode, never an empty name.
        assertEquals(
            PlatformCode.Node.NoCode,
            assertIs<IoFault.Unmapped>(
                assertIs<TransportException>(wrapNodeError(nodeErrorNoCode("x"), reading)).failure,
            ).code,
        )
    }

    @Test
    fun n10_n11_aNameThatDoesNotResolveIsAnUnknownHostByItsCodeNotItsText() {
        listOf("ENOTFOUND", "EAI_NONAME", "EAI_NODATA").forEach {
            val failed = assertIs<TransportFailure.UnknownHost.ResolveFailed>(failureOf(it, dialing), it)
            assertEquals(ResolveFailure.Unexplained, failed.why, it)
        }
        assertEquals(ResolveFailure.TimedOut, assertIs<TransportFailure.UnknownHost.ResolveFailed>(failureOf("EAI_AGAIN", dialing)).why)
    }

    /** libuv's name on Windows for WSAECONNABORTED of a queued write: the system ended the connection, and not a close of ours. */
    @Test
    fun aWriteTheSystemAbortedOnWindowsIsNotOurOwnClose() {
        assertEquals(
            LossKind.DestroyedByOs,
            assertIs<TransportFailure.Closed.LinkLost>(failureOf("ECANCELED", reading, NodeHost.Windows)).why,
        )
        assertIs<ClosedFault.ClosedDuring>(failureOf("ECANCELED", dialing, NodeHost.Windows))
    }

    @Test
    fun n14_n15_ourOwnCloseIsClosed() {
        assertEquals(SocketOperation.Read, assertIs<ClosedFault.ClosedDuring>(failureOf("ECANCELED", reading)).operation)
        listOf("ERR_SOCKET_CLOSED", "ERR_SOCKET_CLOSED_BEFORE_CONNECTION", "ERR_STREAM_DESTROYED").forEach {
            assertEquals(ClosedFault.Closed, failureOf(it, reading), it)
        }
        assertEquals(ClosedFault.WriteFinished, failureOf("ERR_STREAM_WRITE_AFTER_END", reading))
    }

    @Test
    fun n7_n8_aResourceOutsideADialIsAResource() {
        assertIs<TransportFailure.Resource.DescriptorsExhausted>(failureOf("EMFILE", WhileDialing.Not(SocketOperation.Accept)))
        assertIs<TransportFailure.Connect.DescriptorsExhausted>(failureOf("ENFILE", dialing))
        for (code in listOf("ENOMEM", "ENOBUFS")) {
            assertIs<TransportFailure.Resource.OutOfMemory>(failureOf(code, WhileDialing.Not(SocketOperation.Accept)), code)
            assertIs<TransportFailure.Connect.OutOfMemory>(failureOf(code, dialing), code)
        }
    }

    // ==================== a peer's TLS alert: by the number in OpenSSL's text, or by the alert in Node's code ====================

    /** What Node's error says for each alert the peer sent: OpenSSL's text ends in `SSL alert number N`, and the reason is in the code. */
    @Test
    fun aPeersAlertIsTypedByItsNumberWithTheTablesAdvice() {
        val rows =
            listOf(
                Triple("ERR_SSL_TLSV1_ALERT_UNKNOWN_CA", 48, Retry.NotAsIs),
                Triple("ERR_SSL_SSLV3_ALERT_CERTIFICATE_EXPIRED", 45, Retry.NotAsIs),
                Triple("ERR_SSL_SSLV3_ALERT_BAD_CERTIFICATE", 42, Retry.NotAsIs),
                Triple("ERR_SSL_TLSV13_ALERT_CERTIFICATE_REQUIRED", 116, Retry.NotAsIs),
                Triple("ERR_SSL_TLSV1_ALERT_PROTOCOL_VERSION", 70, Retry.NotAsIs),
                Triple("ERR_SSL_SSLV3_ALERT_HANDSHAKE_FAILURE", 40, Retry.NotAsIs),
                Triple("ERR_SSL_TLSV1_ALERT_INTERNAL_ERROR", 80, Retry.Soon),
            )
        for ((code, number, retry) in rows) {
            for (context in listOf(dialing, WhileDialing.Not(SocketOperation.Read))) {
                val withText =
                    nodeError(
                        code,
                        "error:0A000418:SSL routines:ssl3_read_bytes:alert:../ssl/record/rec_layer_s3.c:1586:SSL alert number $number",
                    )
                val fault =
                    assertIs<TlsFault.RefusedByPeer>(
                        assertIs<TransportException>(wrapNodeError(withText, context)).failure,
                        code,
                    )
                assertEquals(TlsAlert(number), fault.alert, code)
                if (context === dialing) assertEquals<Retry>(retry, fault.kind.retry, code)
                // Without the text the code's own alert says the same.
                val codeOnly =
                    assertIs<TlsFault.RefusedByPeer>(
                        assertIs<TransportException>(wrapNodeError(nodeError(code), context)).failure,
                        code,
                    )
                assertEquals(TlsAlert(number), codeOnly.alert, code)
            }
        }
    }

    /** Words that name no alert tell none: the platform's own failure, never a guess from a word. */
    @Test
    fun anSslErrorThatNamesNoAlertIsThePlatformsOwn() {
        val result =
            wrapNodeError(
                nodeError("ERR_SSL_BAD_RECORD_TYPE", "error:0A0001BB:SSL routines:ssl3_read_bytes:bad record type"),
                dialing,
            )
        assertIs<TlsFault.Platform>(assertIs<TransportException>(result).failure)
    }

    /** The alert is told with the moment the call met it: a write's alert is a write's, an accept's came before the peer was known. */
    @Test
    fun anAlertKeepsThePhaseOfItsCall() {
        val phases =
            mapOf(
                SocketOperation.Read to TlsIoPhase.Read,
                SocketOperation.Write to TlsIoPhase.Write,
                SocketOperation.Accept to TlsIoPhase.Handshake,
            )
        for ((site, phase) in phases) {
            for (number in 1..255) {
                val text = "error:0A000438:SSL routines:ssl3_read_bytes:tlsv1 alert:SSL alert number $number"
                val mapped = wrapNodeError(nodeError("ERR_SSL_TLSV1_ALERT_UNKNOWN", text), WhileDialing.Not(site))
                val fault = assertIs<TlsFault.RefusedByPeer>(assertIs<TransportException>(mapped).failure, "alert $number, $site")
                assertEquals(TlsFault.RefusedByPeer(TlsAlert(number), phase), fault, "alert $number, $site")
            }
        }
    }

    /** OpenSSL writes `SSL alert number N` for any alert it received, so every byte comes out as the refusal of the peer with that number. */
    @Test
    fun everyAlertByteComesOutAsTheSameRefusal() {
        for (number in 1..255) {
            val text = "error:0A000438:SSL routines:ssl3_read_bytes:tlsv1 alert:../ssl/record/rec_layer_s3.c:1586:SSL alert number $number"
            val fault =
                assertIs<TlsFault.RefusedByPeer>(
                    assertIs<TransportException>(
                        wrapNodeError(nodeError("ERR_SSL_TLSV1_ALERT_UNKNOWN", text), dialing),
                    ).failure,
                    "alert $number",
                )
            assertEquals(TlsAlert(number), fault.alert, "alert $number")
            assertEquals<Retry>(TlsAlert(number).kindIn(TlsIoPhase.Handshake).retry, fault.kind.retry, "alert $number")
        }
    }
}
