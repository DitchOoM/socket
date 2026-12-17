@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A close finishes its own work whoever cancels around it, on every platform with TCP: the socket is released and the
 * peer reads the end. That is what lets the connect block close in a plain `finally`, with no `NonCancellable` of its own.
 * Three ways a cancel meets a close: the caller was cancelled before it (a close in the `finally` of a cancelled block),
 * the cancel lands while the close is suspended, and the block form's caller is cancelled inside the block.
 */
class CloseUnderCancellationTests {
    private fun tcp() = networkCapabilities().transports.contains(TransportKind.TCP)

    @Test
    fun aCloseByACallerAlreadyCancelledFinishesAndReturns() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withPeer { port, peerEnd ->
                val socket = TcpConnection.connect(LOOPBACK, port).orReturn { fail("no connection: $it") }
                val returned = CompletableDeferred<Unit>()
                launch(start = CoroutineStart.UNDISPATCHED) {
                    cancel()
                    socket.close()
                    returned.complete(Unit)
                }.join()
                assertTrue(returned.isCompleted, "close() threw for a caller cancelled before it, so a finally's close was cut short")
                assertReleased(socket, peerEnd)
            }
        }

    @Test
    fun aCancelThatLandsDuringTheCloseDoesNotCutItShort() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withPeer { port, peerEnd ->
                val socket = TcpConnection.connect(LOOPBACK, port).orReturn { fail("no connection: $it") }
                // Undispatched: the close runs until it first suspends (if it does), and the cancel lands there.
                val closing = launch(start = CoroutineStart.UNDISPATCHED) { socket.close() }
                closing.cancelAndJoin()
                assertReleased(socket, peerEnd)
            }
        }

    @Test
    fun theBlockFormClosesWhenItsCallerIsCancelledInsideTheBlock() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            withPeer { port, peerEnd ->
                val inside = CompletableDeferred<TcpConnection>()
                val caller =
                    launch {
                        TcpConnection
                            .connect(LOOPBACK, port) {
                                inside.complete(this)
                                awaitCancellation()
                            }.orReturn { fail("no connection: $it") }
                    }
                val socket = withTimeout(WAIT) { inside.await() }
                caller.cancelAndJoin()
                assertReleased(socket, peerEnd)
            }
        }

    /** A server whose one connection reads until its end, which [block] gets as `peerEnd`. */
    private suspend fun withPeer(block: suspend CoroutineScope.(port: Int, peerEnd: CompletableDeferred<End>) -> Unit) {
        val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
        try {
            coroutineScope {
                val peerEnd = CompletableDeferred<End>()
                val serving = launch { server.serve { peerEnd.complete(readEach { }) } }
                try {
                    block(server.port, peerEnd)
                } finally {
                    serving.cancelAndJoin()
                }
            }
        } finally {
            server.close()
        }
    }

    private suspend fun assertReleased(
        socket: TcpConnection,
        peerEnd: CompletableDeferred<End>,
    ) {
        assertFalse(socket.isOpen, "the socket is still open after its close")
        val end = withTimeout(WAIT) { peerEnd.await() }
        assertTrue(end is End.PeerFinished || end is End.PeerReset, "the peer did not read our close as its end: $end")
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
    }
}
