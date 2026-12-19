package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.tcp.linux.*
import com.ditchoom.transport.SocketClosedException
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.SocketTimeoutException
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
        assertIs<SocketConnectionException.Refused>(ex)
    }

    @Test
    fun econnreset_producesConnectionReset() {
        val ex = mapErrnoToException(ECONNRESET, "recv")
        assertIs<SocketClosedException.ConnectionReset>(ex)
    }

    @Test
    fun econnaborted_producesConnectionReset() {
        val ex = mapErrnoToException(ECONNABORTED, "recv")
        assertIs<SocketClosedException.ConnectionReset>(ex)
    }

    @Test
    fun epipe_producesBrokenPipe() {
        val ex = mapErrnoToException(EPIPE, "send")
        assertIs<SocketClosedException.BrokenPipe>(ex)
    }

    @Test
    fun enotconn_producesBrokenPipe() {
        val ex = mapErrnoToException(ENOTCONN, "send")
        assertIs<SocketClosedException.BrokenPipe>(ex)
    }

    @Test
    fun eshutdown_producesBrokenPipe() {
        val ex = mapErrnoToException(ESHUTDOWN, "send")
        assertIs<SocketClosedException.BrokenPipe>(ex)
    }

    @Test
    fun ebadf_producesSocketClosed() {
        // EBADF surfaces when an in-flight send/recv hits an fd the peer-close race already
        // closed (closeInternal set sockfd = -1). The fd is gone → the socket is closed.
        val ex = mapErrnoToException(EBADF, "send")
        assertIs<SocketClosedException>(ex)
    }

    @Test
    fun ecanceled_producesSocketClosed() {
        // io_uring completes in-flight SQEs with -ECANCELED when their fd is closed (a deliberate
        // close, not coroutine cancellation — that path rethrows CancellationException upstream).
        val ex = mapErrnoToException(ECANCELED, "recv")
        assertIs<SocketClosedException>(ex)
    }

    @Test
    fun enetunreach_producesNetworkUnreachable() {
        val ex = mapErrnoToException(ENETUNREACH, "connect", dialing)
        assertIs<SocketConnectionException.NetworkUnreachable>(ex)
    }

    @Test
    fun ehostunreach_producesHostUnreachable() {
        val ex = mapErrnoToException(EHOSTUNREACH, "connect", dialing)
        assertIs<SocketConnectionException.HostUnreachable>(ex)
    }

    @Test
    fun etimedout_producesSocketTimeoutException() {
        val ex = mapErrnoToException(ETIMEDOUT, "read")
        assertIs<SocketTimeoutException>(ex)
    }

    @Test
    fun etime_producesSocketTimeoutException() {
        val ex = mapErrnoToException(ETIME, "read")
        assertIs<SocketTimeoutException>(ex)
    }

    @Test
    fun eagain_producesSocketTimeoutException() {
        val ex = mapErrnoToException(EAGAIN, "recv")
        assertIs<SocketTimeoutException>(ex)
    }

    @Test
    fun unknownErrno_producesSocketIOException() {
        val ex = mapErrnoToException(999, "op")
        assertIs<SocketIOException>(ex)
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
            } catch (e: SocketException) {
                e
            }
        assertIs<SocketConnectionException.Refused>(ex)
    }

    @Test
    fun throwFromResult_enetunreach() {
        val ex =
            try {
                throwFromResult(-ENETUNREACH, "connect", dialing)
            } catch (e: SocketException) {
                e
            }
        assertIs<SocketConnectionException.NetworkUnreachable>(ex)
    }

    @Test
    fun throwFromResult_ehostunreach() {
        val ex =
            try {
                throwFromResult(-EHOSTUNREACH, "connect", dialing)
            } catch (e: SocketException) {
                e
            }
        assertIs<SocketConnectionException.HostUnreachable>(ex)
    }

    @Test
    fun throwFromResult_econnreset() {
        val ex =
            try {
                throwFromResult(-ECONNRESET, "recv")
            } catch (e: SocketException) {
                e
            }
        assertIs<SocketClosedException.ConnectionReset>(ex)
    }

    @Test
    fun throwFromResult_epipe() {
        val ex =
            try {
                throwFromResult(-EPIPE, "send")
            } catch (e: SocketException) {
                e
            }
        assertIs<SocketClosedException.BrokenPipe>(ex)
    }

    @Test
    fun throwFromResult_ebadf() {
        // The exact path the failing harness test hit: an io_uring send returned -EBADF (the read
        // path had already closed the fd), throwFromResult negates it and maps. Must be a clean
        // SocketClosedException, not the generic SocketIOException that escaped the test's catch.
        val ex =
            try {
                throwFromResult(-EBADF, "send")
            } catch (e: SocketException) {
                e
            }
        assertIs<SocketClosedException>(ex)
    }

    @Test
    fun throwFromResult_etimedout() {
        val ex =
            try {
                throwFromResult(-ETIMEDOUT, "read")
            } catch (e: SocketException) {
                e
            }
        assertIs<SocketTimeoutException>(ex)
    }
}
