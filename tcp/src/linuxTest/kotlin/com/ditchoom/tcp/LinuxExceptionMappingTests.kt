package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.retry
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EACCES
import platform.posix.EADDRINUSE
import platform.posix.EADDRNOTAVAIL
import platform.posix.EAFNOSUPPORT
import platform.posix.EAGAIN
import platform.posix.EALREADY
import platform.posix.EBADF
import platform.posix.ECANCELED
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.ECONNRESET
import platform.posix.EDESTADDRREQ
import platform.posix.EFAULT
import platform.posix.EHOSTDOWN
import platform.posix.EHOSTUNREACH
import platform.posix.EINPROGRESS
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.EISCONN
import platform.posix.EMSGSIZE
import platform.posix.ENETDOWN
import platform.posix.ENETUNREACH
import platform.posix.ENOBUFS
import platform.posix.ENODEV
import platform.posix.ENOMEM
import platform.posix.ENONET
import platform.posix.ENOPROTOOPT
import platform.posix.ENOTCONN
import platform.posix.ENOTSOCK
import platform.posix.EOPNOTSUPP
import platform.posix.EPERM
import platform.posix.EPIPE
import platform.posix.EPROTO
import platform.posix.EPROTONOSUPPORT
import platform.posix.EPROTOTYPE
import platform.posix.ESHUTDOWN
import platform.posix.ETIME
import platform.posix.ETIMEDOUT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Unit tests for [mapErrnoToException] — the single errno → exception mapping function on Linux.
 *
 * Each test passes a synthetic errno and verifies the returned exception subtype.
 * No real I/O, no sockets, no network — pure mapping logic.
 */
@OptIn(ExperimentalForeignApi::class)
class LinuxExceptionMappingTests {
    private val dialing = WhileDialing.To(Dialed.Target(Dial("example.com", 80)))

    @Test
    fun econnrefused_producesRefused() {
        val ex = mapErrnoToException(ECONNREFUSED, "connect", dialing)
        assertIs<TransportFailure.Connect.Refused>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun econnreset_producesConnectionReset() {
        val ex = mapErrnoToException(ECONNRESET, "recv")
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun l26b_econnaborted_atConnect_isTheOsDestroyingTheSocketWhileConnecting() {
        val ex = mapErrnoToException(ECONNABORTED, "connect", dialing)
        val leaf = assertIs<TransportFailure.Connect.LinkLost>(assertIs<TransportException>(ex).failure)
        assertEquals(LossKind.DestroyedByOs, leaf.why)
    }

    private fun failureOf(
        errno: Int,
        operation: String,
        context: WhileDialing = WhileDialing.Not(SocketOperation.Read),
    ) = assertIs<TransportException>(mapErrnoToException(errno, operation, context)).failure

    // Each row below is the row's errno fed to the mapper (pinned): the conditions need a dead peer, a netd, or root, which a loopback test cannot make.

    @Test
    fun l26_econnaborted_onReadOrSend_isDestroyedByOs() {
        listOf("recv", "send").forEach { op ->
            assertEquals(LossKind.DestroyedByOs, assertIs<TransportFailure.Closed.LinkLost>(failureOf(ECONNABORTED, op)).why, op)
        }
    }

    @Test
    fun l10_etimedout_onReadOrSend_isPeerUnanswered() {
        listOf("recv", "send", "sendmsg", "shutdown").forEach { op ->
            assertEquals(LossKind.PeerUnanswered, assertIs<TransportFailure.Closed.LinkLost>(failureOf(ETIMEDOUT, op)).why, op)
        }
    }

    @Test
    fun anOptionOrFlagThatTheSystemRefusesIsNotALostLink() {
        listOf("setsockopt(TCP_NODELAY)", "setsockopt(SO_KEEPALIVE)", "fcntl(F_SETFL)").forEach { op ->
            listOf(ETIMEDOUT, ENOPROTOOPT, EHOSTUNREACH).forEach { errno ->
                val failure = failureOf(errno, op)
                assertTrue(failure !is TransportFailure.Closed, "$op errno $errno answered $failure")
            }
        }
    }

    @Test
    fun enetdown_isThisDevicesNetwork() {
        assertIs<TransportFailure.Connect.NetworkUnreachable>(failureOf(ENETDOWN, "connect", dialing))
        for (op in listOf("recv", "send")) {
            assertEquals(LossKind.NetworkGone, assertIs<TransportFailure.Closed.LinkLost>(failureOf(ENETDOWN, op), op).why, op)
        }
    }

    @Test
    fun l9_etimedout_atConnect_isTheSystemGivingUp() {
        assertIs<TransportFailure.Connect.OsTimedOut>(failureOf(ETIMEDOUT, "connect", dialing))
    }

    @Test
    fun l8_theKernelsSoftErrors_onReadOrSend_arePeerUnanswered() {
        listOf(ENETUNREACH, EHOSTUNREACH, EHOSTDOWN, ENONET, EPROTO, ENOPROTOOPT, EOPNOTSUPP, EMSGSIZE).forEach { errno ->
            val lost = assertIs<TransportFailure.Closed.LinkLost>(failureOf(errno, "recv"), "errno $errno")
            assertEquals(LossKind.PeerUnanswered, lost.why, "errno $errno")
        }
    }

    @Test
    fun l8_theSameErrnosAtConnectKeepTheirConnectLeaves() {
        assertIs<TransportFailure.Connect.NetworkUnreachable>(failureOf(ENETUNREACH, "connect", dialing))
        assertIs<TransportFailure.Connect.HostUnreachable>(failureOf(EHOSTUNREACH, "connect", dialing))
    }

    @Test
    fun l18_eacces_andEperm_atConnect_areTheSystemsPolicy() {
        listOf(EACCES, EPERM).forEach { errno ->
            val denied = assertIs<TransportFailure.Connect.AccessDenied>(failureOf(errno, "connect", dialing), "errno $errno")
            assertEquals(NetworkAccess.SystemPolicy, denied.access)
            assertEquals<FailureKind>(FailureKind.needsUser(UserAction.ChangeSystemPolicy), denied.kind)
        }
    }

    @Test
    fun l18_eperm_atSocket_isTheSystemsPolicy() {
        val denied = assertIs<TransportFailure.Connect.AccessDenied>(failureOf(EPERM, "socket", dialing))
        assertEquals(NetworkAccess.SystemPolicy, denied.access)
    }

    @Test
    fun l23b_einval_atConnect_isARoutePolicy() {
        val denied = assertIs<TransportFailure.Connect.AccessDenied>(failureOf(EINVAL, "connect", dialing))
        assertEquals(NetworkAccess.RoutePolicy, denied.access)
    }

    @Test
    fun einval_elsewhere_isNotARoutePolicy() {
        assertIs<IoFault.CallRejected>(failureOf(EINVAL, "setsockopt"))
        assertIs<IoFault.Unmapped>(failureOf(EINVAL, "connect"))
    }

    @Test
    fun epipe_producesBrokenPipe() {
        val ex = mapErrnoToException(EPIPE, "send")
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun enotconn_onASend_isACallTheLibraryMadeWrongly() {
        // L24b (stream.c:69-71 @ v6.18): tcp_sendmsg never returns ENOTCONN, so seeing it means the call itself was wrong.
        val ex = mapErrnoToException(ENOTCONN, "send")
        assertIs<IoFault.CallRejected>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun enotconn_onAShutdown_isTheConnectionTheKernelAlreadyEnded() {
        // L24c (af_inet.c:916-918 @ v6.18): inet_shutdown answers ENOTCONN in TCP_CLOSE, which is where a received RST leaves a connection that was
        // up (tcp.c tcp_reset -> tcp_done). closeWrite only shuts down a connection this side opened or accepted, so the peer reset it first.
        val ex = mapErrnoToException(ENOTCONN, "shutdown")
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun eshutdown_producesBrokenPipe() {
        val ex = mapErrnoToException(ESHUTDOWN, "send")
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun ebadf_producesSocketClosed() {
        // EBADF surfaces when an in-flight send/recv hits an fd the peer-close race already
        // closed (closeInternal set sockfd = -1). The fd is gone → the socket is closed.
        val ex = mapErrnoToException(EBADF, "send")
        assertIs<TransportFailure.Closed>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun ecanceled_producesSocketClosed() {
        // io_uring completes an in-flight SQE with -ECANCELED when a cancel request ends it (our close cancels what a lane
        // has parked; closing the fd alone does not, the request holds its own file reference). Coroutine cancellation is
        // another path: it rethrows CancellationException upstream.
        val ex = mapErrnoToException(ECANCELED, "recv")
        assertIs<TransportFailure.Closed>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun enetunreach_producesNetworkUnreachable() {
        val ex = mapErrnoToException(ENETUNREACH, "connect", dialing)
        assertIs<TransportFailure.Connect.NetworkUnreachable>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun ehostunreach_producesHostUnreachable() {
        val ex = mapErrnoToException(EHOSTUNREACH, "connect", dialing)
        assertIs<TransportFailure.Connect.HostUnreachable>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun etimedout_atConnect_producesOsTimedOut() {
        // The kernel's: the SYNs went unanswered. Our own deadlines never arrive as an errno (RingCompletion.DeadlineExpired).
        val ex = mapErrnoToException(ETIMEDOUT, "connect", dialing)
        assertIs<TransportFailure.Connect.OsTimedOut>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun etime_onARecv_isACallRejected() {
        // L11: ETIME comes only from io_uring timeout ops, which the repo never submits.
        val ex = mapErrnoToException(ETIME, "recv")
        assertIs<IoFault.CallRejected>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun eagain_onARecv_isACallRejected() {
        // L12: a read or a send that is told EAGAIN goes on (StreamAnswer.Again); only a caller that asks the table itself gets this row.
        val ex = mapErrnoToException(EAGAIN, "recv")
        assertIs<IoFault.CallRejected>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun unknownErrno_isUnmappedWithTheErrnoKept() {
        val ex = mapErrnoToException(999, "op")
        val unmapped = assertIs<IoFault.Unmapped>(assertIs<TransportException>(ex).failure)
        assertEquals(PlatformCode.Errno(999), unmapped.code)
    }

    @Test
    fun message_containsOperationAndErrno() {
        val ex = mapErrnoToException(ECONNREFUSED, "connect", dialing)
        assertTrue(ex.message.contains("connect"), "message should contain operation name")
        assertTrue(ex.message.contains("errno="), "message should contain errno")
    }

    // ── The new leaves, one row of platform-error-map-2026-12-20 section 11.2 each (L-rows), with their facts ──

    private val at8080 = LocalPort.At(Port(8080))
    private val binding = WhileDialing.Binding(at8080)

    private fun row(
        name: String,
        errno: Int,
        operation: String,
        context: WhileDialing,
        expected: (TransportFailure) -> Unit,
    ) {
        try {
            expected(failureOf(errno, operation, context))
        } catch (e: AssertionError) {
            throw AssertionError("$name (errno $errno @ $operation): ${e.message}", e)
        }
    }

    @Test
    fun theNewLeavesRowByRow() {
        row("L9", ETIMEDOUT, "connect", dialing) { assertIs<TransportFailure.Connect.OsTimedOut>(it) }
        row("L22", EADDRNOTAVAIL, "connect", dialing) { assertIs<TransportFailure.Connect.NoLocalPort>(it) }
        row("L19", EACCES, "bind", binding) { assertEquals(at8080, assertIs<TransportFailure.Listen.PermissionDenied>(it).port) }
        row("L20 bind", EADDRINUSE, "bind", binding) { assertEquals(at8080, assertIs<TransportFailure.Listen.AddressInUse>(it).port) }
        row("L20 listen", EADDRINUSE, "listen", binding) { assertIs<TransportFailure.Listen.AddressInUse>(it) }
        row("L21", EADDRNOTAVAIL, "bind", binding) { assertIs<TransportFailure.Listen.AddressNotLocal>(it) }
        row("L21, a zone of no interface", ENODEV, "bind", binding) { assertIs<TransportFailure.Listen.AddressNotLocal>(it) }
        // L22: EADDRINUSE at a connect has no producing path.
        row(
            "L22 note",
            EADDRINUSE,
            "connect",
            dialing,
        ) { assertEquals(PlatformCode.Errno(EADDRINUSE), assertIs<IoFault.Unmapped>(it).code) }
        // L14, L15: the kernel had no memory or buffers for the call.
        for (errno in listOf(ENOMEM, ENOBUFS)) {
            row("L14/L15 dial", errno, "connect", dialing) { assertIs<TransportFailure.Connect.OutOfMemory>(it) }
            row("L14/L15 bind", errno, "bind", binding) { assertIs<TransportFailure.Resource.OutOfMemory>(it) }
        }
        // L30, L31, L32: ICMP errors that arrive in SYN_SENT.
        row("L30", ENOPROTOOPT, "connect", dialing) { assertIs<TransportFailure.Connect.Refused>(it) }
        row("L31", EOPNOTSUPP, "connect", dialing) { assertIs<TransportFailure.Connect.HostUnreachable>(it) }
        row("L32 hostdown", EHOSTDOWN, "connect", dialing) { assertIs<TransportFailure.Connect.HostUnreachable>(it) }
        row("L32 nonet", ENONET, "connect", dialing) { assertIs<TransportFailure.Connect.HostUnreachable>(it) }
        // L2: a refusal on any call but the connect.
        row("L2", ECONNREFUSED, "recv", WhileDialing.Not(SocketOperation.Read)) { assertIs<IoFault.CallRejected>(it) }
        // L23: our own call passed a bad pointer, family, state or option.
        listOf(EFAULT, ENOTSOCK, EAFNOSUPPORT, EISCONN, EALREADY, EDESTADDRREQ, EPROTOTYPE, EPROTONOSUPPORT, EINPROGRESS, EINVAL).forEach {
            row("L23/L29", it, "setsockopt", WhileDialing.Not(SocketOperation.Open)) { failure ->
                assertEquals(PlatformCode.Errno(it), assertIs<IoFault.CallRejected>(failure).code)
            }
        }
        // L24, L24b: never connected. (A shutdown's ENOTCONN is the peer's reset: enotconn_onAShutdown_isTheConnectionTheKernelAlreadyEnded.)
        val calls = listOf("recv" to SocketOperation.Read, "send" to SocketOperation.Write)
        calls.forEach { (op, site) ->
            row("L24 $op", ENOTCONN, op, WhileDialing.Not(site)) { assertEquals(site, assertIs<IoFault.CallRejected>(it).operation) }
        }
        // L12: StreamAnswer.Again before it gets here. L11: never the kernel's answer on a recv or send.
        row("L12 recv", EAGAIN, "recv", WhileDialing.Not(SocketOperation.Read)) { assertIs<IoFault.CallRejected>(it) }
        row("L12 send", EAGAIN, "send", WhileDialing.Not(SocketOperation.Write)) { assertIs<IoFault.CallRejected>(it) }
        row("L11", ETIME, "recv", WhileDialing.Not(SocketOperation.Read)) { assertIs<IoFault.CallRejected>(it) }
        // L13, L25, L33: no producing path found, kept raw at their site.
        row("L13", EAGAIN, "connect", dialing) { assertEquals(SocketOperation.Connect, assertIs<IoFault.Unmapped>(it).site) }
        row("L25", ESHUTDOWN, "accept", WhileDialing.Not(SocketOperation.Accept)) { assertIs<TransportFailure.Closed.BrokenPipe>(it) }
        // L28 (io_uring/net.c io_recv, io_send, io_sendmsg @ v6.18): a cancelled operation that ran on a worker, so our close.
        row("L28 recv", EINTR, "recv", WhileDialing.Not(SocketOperation.Read)) { assertIs<ClosedFault.Platform>(it) }
        row("L28 send", EINTR, "sendmsg", WhileDialing.Not(SocketOperation.Write)) { assertIs<ClosedFault.Platform>(it) }
        row("L33", EPROTO, "connect", dialing) { assertEquals(PlatformCode.Errno(EPROTO), assertIs<IoFault.Unmapped>(it).code) }
        // L8 outside an established link: a soft error at an accept names nothing.
        row("L8 accept", ENETUNREACH, "accept", WhileDialing.Not(SocketOperation.Accept)) { assertIs<IoFault.Unmapped>(it) }
    }

    @Test
    fun everyUnmappedAndCallRejectedIsNeverRetriedAsItIs() {
        val calls = listOf(EAGAIN to "connect", EPROTO to "connect", EINVAL to "bind", ENOTCONN to "recv", 999 to "x")
        calls.forEach { (errno, op) ->
            val failure = failureOf(errno, op, notDialing(op))
            assertEquals<Retry>(Retry.NotAsIs, failure.kind.retry, "errno $errno @ $op")
            assertEquals<FailureKind>(FailureKind.unexpected, failure.kind, "errno $errno @ $op")
        }
    }

    // -- throwFromResult wiring tests --
    // These call the actual production entry point that connectWithIoUring,
    // handleReadError, and handleWriteError delegate to, proving the
    // wiring is correct end-to-end with real platform errno constants.

    @Test
    fun throwFromResult_econnrefused() {
        val ex =
            try {
                throwFromResult(-ECONNREFUSED, "connect", dialing)
            } catch (e: TransportException) {
                e
            }
        assertIs<TransportFailure.Connect.Refused>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun throwFromResult_enetunreach() {
        val ex =
            try {
                throwFromResult(-ENETUNREACH, "connect", dialing)
            } catch (e: TransportException) {
                e
            }
        assertIs<TransportFailure.Connect.NetworkUnreachable>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun throwFromResult_ehostunreach() {
        val ex =
            try {
                throwFromResult(-EHOSTUNREACH, "connect", dialing)
            } catch (e: TransportException) {
                e
            }
        assertIs<TransportFailure.Connect.HostUnreachable>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun throwFromResult_econnreset() {
        val ex =
            try {
                throwFromResult(-ECONNRESET, "recv")
            } catch (e: TransportException) {
                e
            }
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun throwFromResult_epipe() {
        val ex =
            try {
                throwFromResult(-EPIPE, "send")
            } catch (e: TransportException) {
                e
            }
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun throwFromResult_ebadf() {
        // The exact path the failing harness test hit: an io_uring send returned -EBADF (the read
        // path had already closed the fd), throwFromResult negates it and maps. Must be a clean
        // SocketClosedException, not the generic SocketIOException that escaped the test's catch.
        val ex =
            try {
                throwFromResult(-EBADF, "send")
            } catch (e: TransportException) {
                e
            }
        assertIs<TransportFailure.Closed>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun throwFromResult_etimedout() {
        val ex =
            try {
                throwFromResult(-ETIMEDOUT, "recv")
            } catch (e: TransportException) {
                e
            }
        assertIs<TransportFailure.Closed.LinkLost>(assertIs<TransportException>(ex).failure)
    }
}
