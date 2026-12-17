package com.ditchoom.tcp

import com.ditchoom.transport.LocalCloseEndedRead
import com.ditchoom.transport.TcpConnection
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Runs [block] and closes this socket on every exit, a cancelled one included. A server handler that closes
 * its socket only after its last read or write never reaches the close when the test cancels the server while
 * the handler still waits on that I/O — an echo can reach the test's client before the server has seen its own
 * write complete — and the socket outlives the test.
 */
internal suspend inline fun <R> TcpConnection.closeAfter(block: () -> R): R =
    try {
        block()
    } finally {
        withContext(NonCancellable) { close() }
    }

/**
 * Collects accepted sockets, running [handle] on each under [closeAfter]. A handler whose read this side's own close ended
 * (a test closes the server, which closes what it accepted, before it cancels the serving job) is over, not failed: a throw
 * there would leave the job as an uncaught exception, which on Node lands in whichever test runs next (run 49453471848:
 * GatheredWriteTests.aHeaderAndASmallBodyArriveBackToBack, then MockSocketTests.mockReadReturnsEnqueuedData).
 */
internal suspend fun Flow<TcpConnection>.serveEach(handle: suspend (TcpConnection) -> Unit) =
    collect { client ->
        client.closeAfter {
            try {
                handle(client)
            } catch (_: LocalCloseEndedRead) {
                // Our own teardown ended the read.
            }
        }
    }
