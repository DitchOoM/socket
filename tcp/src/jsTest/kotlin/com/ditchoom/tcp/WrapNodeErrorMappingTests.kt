package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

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
        val result = wrapNodeError(nodeError("ECONNREFUSED", "connect ECONNREFUSED 127.0.0.1:8080"), dialing, NodeHost.Other)
        assertIs<TransportFailure.Connect.Refused>(assertIs<TransportException>(result).failure)
    }

    // ==================== ETIMEDOUT ====================

    @Test
    fun etimedout_mapsToSocketTimeoutException() {
        val result = wrapNodeError(nodeError("ETIMEDOUT", "connect ETIMEDOUT 10.0.0.1:443"), dialing, NodeHost.Other)
        assertIs<TransportFailure.Timeout>(assertIs<TransportException>(result).failure)
        assertTrue(result.message.contains("timed out", ignoreCase = true))
    }

    // N5b, N6 and N22 feed the libuv code to the mapper (pinned): the conditions need a dead peer or a netd, which a loopback test cannot make.

    @Test
    fun n5b_etimedoutOnReadOrWrite_isPeerUnanswered() {
        val result = wrapNodeError(nodeError("ETIMEDOUT", "read ETIMEDOUT"), WhileDialing.Not, NodeHost.Other)
        assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(assertIs<TransportException>(result).failure).kind)
    }

    @Test
    fun n6_theKeptIcmpCodesOnReadOrWrite_arePeerUnanswered() {
        listOf("ENETUNREACH", "EHOSTUNREACH", "EHOSTDOWN").forEach { code ->
            val result = wrapNodeError(nodeError(code, "write $code"), WhileDialing.Not, NodeHost.Other)
            assertEquals(
                LossKind.PeerUnanswered,
                assertIs<TransportFailure.Closed.LinkLost>(assertIs<TransportException>(result).failure).kind,
                code,
            )
        }
    }

    @Test
    fun n22_econnabortedOnReadOrWrite_isDestroyedByOsOnEveryHostButWindows() {
        val result = wrapNodeError(nodeError("ECONNABORTED", "read ECONNABORTED"), WhileDialing.Not, NodeHost.Other)
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Closed.LinkLost>(assertIs<TransportException>(result).failure).kind)
    }

    @Test
    fun n22_econnabortedAtConnect_isTheOsDestroyingTheSocketWhileConnectingOnEveryHostButWindows() {
        val dialing = WhileDialing.To(Dialed.Target(Dial("example.com", 80)))
        val result = wrapNodeError(nodeError("ECONNABORTED", "connect ECONNABORTED"), dialing, NodeHost.Other)
        assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Connect.LinkLost>(assertIs<TransportException>(result).failure).kind)
        val windows = wrapNodeError(nodeError("ECONNABORTED", "connect ECONNABORTED"), dialing, NodeHost.Windows)
        assertTrue(assertIs<TransportException>(windows).failure !is TransportFailure.Connect.LinkLost)
    }

    @Test
    fun n22_econnabortedOnReadOrWriteOnWindows_staysUnmapped() {
        val result = wrapNodeError(nodeError("ECONNABORTED", "read ECONNABORTED"), WhileDialing.Not, NodeHost.Windows)
        assertIs<IoFault.Platform>(assertIs<TransportException>(result).failure)
    }

    // ==================== ECONNRESET ====================

    @Test
    fun econnreset_mapsToConnectionReset() {
        val result = wrapNodeError(nodeError("ECONNRESET", "read ECONNRESET"), WhileDialing.Not, NodeHost.Other)
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(result).failure)
    }

    // ==================== EPIPE ====================

    @Test
    fun epipe_mapsToBrokenPipe() {
        val result = wrapNodeError(nodeError("EPIPE", "write EPIPE"), WhileDialing.Not, NodeHost.Other)
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(result).failure)
    }

    // ==================== ENETUNREACH ====================

    @Test
    fun enetunreach_mapsToNetworkUnreachable() {
        val result = wrapNodeError(nodeError("ENETUNREACH", "connect ENETUNREACH 192.0.2.1:80"), dialing, NodeHost.Other)
        assertIs<TransportFailure.Connect.NetworkUnreachable>(assertIs<TransportException>(result).failure)
    }

    // ==================== EHOSTUNREACH ====================

    @Test
    fun ehostunreach_mapsToHostUnreachable() {
        val result = wrapNodeError(nodeError("EHOSTUNREACH", "connect EHOSTUNREACH 198.51.100.1:80"), dialing, NodeHost.Other)
        assertIs<TransportFailure.Connect.HostUnreachable>(assertIs<TransportException>(result).failure)
    }

    // ==================== DNS (getaddrinfo) ====================

    @Test
    fun getaddrinfo_mapsToSocketUnknownHostException() {
        val result = wrapNodeError(nodeErrorNoCode("getaddrinfo ENOTFOUND bad.host"), dialing, NodeHost.Other)
        assertIs<TransportFailure.UnknownHost>(assertIs<TransportException>(result).failure)
    }

    // ==================== TLS errors ====================

    @Test
    fun errTls_mapsToSSLProtocolException() {
        val result = wrapNodeError(nodeErrorNoCode("ERR_TLS_CERT_ALTNAME_INVALID"), WhileDialing.Not, NodeHost.Other)
        assertIs<TlsFault>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun sslError_mapsToSSLProtocolException() {
        val result = wrapNodeError(nodeErrorNoCode("SSL routines:ssl3_get_record:wrong version number"), WhileDialing.Not, NodeHost.Other)
        assertIs<TlsFault>(assertIs<TransportException>(result).failure)
    }

    // ==================== Fallback ====================

    @Test
    fun unknownError_mapsToSocketIOException() {
        val result = wrapNodeError(nodeErrorNoCode("something unexpected"), WhileDialing.Not, NodeHost.Other)
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }

    @Test
    fun errorWithUnknownCode_mapsToSocketIOException() {
        val result = wrapNodeError(nodeError("ENOENT", "ENOENT: no such file"), WhileDialing.Not, NodeHost.Other)
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }

    // ==================== General (no direct mapping — tested via integration) ====================

    @Test
    fun closedSocketRead_errorWithNoCode_mapsToSocketIOException() {
        // wrapNodeError has no explicit "General" path — unknown errors become SocketIOException
        // SocketClosedException.General is produced by the read/write paths in NodeSocketClient,
        // not by wrapNodeError. This test documents that wrapNodeError's fallback is SocketIOException.
        val result = wrapNodeError(nodeErrorNoCode("channel closed"), WhileDialing.Not, NodeHost.Other)
        assertIs<TransportFailure.Io>(assertIs<TransportException>(result).failure)
    }
}
