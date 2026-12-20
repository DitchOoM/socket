package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.ECANCELED
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.ECONNRESET
import platform.posix.EHOSTUNREACH
import platform.posix.ENETUNREACH
import platform.posix.ENOTCONN
import platform.posix.EPIPE
import platform.posix.ESHUTDOWN
import platform.posix.ETIME
import platform.posix.ETIMEDOUT
import kotlin.test.Test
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
    fun econnaborted_producesConnectionReset() {
        val ex = mapErrnoToException(ECONNABORTED, "recv")
        assertIs<TransportFailure.Closed.ConnectionReset>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun epipe_producesBrokenPipe() {
        val ex = mapErrnoToException(EPIPE, "send")
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun enotconn_producesBrokenPipe() {
        val ex = mapErrnoToException(ENOTCONN, "send")
        assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(ex).failure)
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
    fun etimedout_producesSocketTimeoutException() {
        // The kernel's: TCP gave up on the peer. Our own deadlines never arrive as an errno (RingCompletion.DeadlineExpired).
        val ex = mapErrnoToException(ETIMEDOUT, "read")
        assertIs<TransportFailure.Timeout.Platform>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun etime_producesSocketTimeoutException() {
        val ex = mapErrnoToException(ETIME, "read")
        assertIs<TransportFailure.Timeout>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun eagain_producesSocketTimeoutException() {
        val ex = mapErrnoToException(EAGAIN, "recv")
        assertIs<TransportFailure.Timeout>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun unknownErrno_producesSocketIOException() {
        val ex = mapErrnoToException(999, "op")
        assertIs<TransportFailure.Io>(assertIs<TransportException>(ex).failure)
    }

    @Test
    fun message_containsOperationAndErrno() {
        val ex = mapErrnoToException(ECONNREFUSED, "connect", dialing)
        assertTrue(ex.message.contains("connect"), "message should contain operation name")
        assertTrue(ex.message.contains("errno="), "message should contain errno")
    }

    // ── throwFromResult wiring tests ──────────────────────────────────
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
                throwFromResult(-ETIMEDOUT, "read")
            } catch (e: TransportException) {
                e
            }
        assertIs<TransportFailure.Timeout>(assertIs<TransportException>(ex).failure)
    }
}
