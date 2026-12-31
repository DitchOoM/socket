@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import com.ditchoom.transport.isNodeJs
import com.ditchoom.transport.nodeModule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val nextLoopTurn: dynamic = js("setImmediate")

/**
 * Node closes a socket at the first error a call on it meets, and libuv then cancels the write that is still out (`ECANCELED`). The
 * error comes first, in the socket's `error` event; the write's own callback after it. On Linux the read hears a peer's reset, so there
 * this is the order of every reset under a write that waits. Here the order is forced on every system: the socket's `write` keeps its
 * callback and sends nothing, Node itself destroys the socket with the error, and the callback is then told that it was cancelled. The
 * socket is a stream of Node's own with no network under it, on a dialled connection and on an accepted one.
 */
class NodeCancelledByTheEndTests {
    /** Our connection, whose one write is out and answered only by [cancelled]. */
    private class Held(
        val ours: NodeSocket,
    ) {
        private val raw: dynamic = ours.netSocket.asDynamic()
        private var told: dynamic = null

        init {
            raw.write = { _: dynamic, callback: dynamic ->
                told = callback
                false
            }
        }

        /** Node destroys the socket for an error of [code] that a read met; its `error` event is over when this returns. */
        suspend fun lostTo(code: String) {
            raw.destroy(nodeError(code, "read"))
            aTurn()
        }

        /** The peer finished sending. */
        suspend fun peerFinished() {
            raw.emit("end")
            aTurn()
        }

        fun cancelled() {
            assertTrue(told != null, "the write was not handed to Node")
            told(nodeError("ECANCELED", "write"))
        }

        private fun nodeError(
            code: String,
            call: String,
        ): dynamic {
            val error: dynamic = js("new Error()")
            error.message = "$call $code"
            error.code = code
            error.syscall = call
            return error
        }

        private suspend fun aTurn() {
            val turned = CompletableDeferred<Unit>()
            nextLoopTurn { turned.complete(Unit) }
            turned.await()
        }
    }

    private fun unconnected(): Socket {
        val duplex = nodeModule("stream").Duplex
        val options: dynamic = js("({ allowHalfOpen: true, read: function () {} })")
        val socket: dynamic = js("new duplex(options)")
        socket.unref = { socket }
        return socket.unsafeCast<Socket>()
    }

    /** This connection with [socket] as the one it has, open; nothing hears the socket yet. */
    private fun <C : NodeSocket> C.on(socket: Socket): C {
        netSocket = socket
        isClosed = false
        return this
    }

    private fun onBothSides(test: suspend CoroutineScope.(Held) -> Unit) =
        runTest {
            if (!isNodeJs) return@runTest
            val dialled = unconnected()
            test(Held(NodeTcpConnection(config, NetworkBinding.DefaultRoute).on(dialled).apply { hearDialled(dialled) }))
            val accepted = unconnected()
            test(Held(NodeSocket(config).on(accepted).apply { hearAccepted(accepted) }))
        }

    /** What the write answers that is out while [ends] happens and is then cancelled. */
    private suspend fun CoroutineScope.writeUnder(
        held: Held,
        ends: suspend Held.() -> Unit,
    ): Failure {
        val writing = async(start = CoroutineStart.UNDISPATCHED) { held.ours.write(bytesOf("waits")) }
        held.ends()
        held.cancelled()
        return writing.await().failure()
    }

    private fun Outcome<*, *>.failure(): Failure = fold({ error("the write answered that it went") }, { it })

    @Test
    fun aWriteCancelledByThePeersResetAnswersTheReset() =
        onBothSides { held ->
            assertIs<End.PeerReset>(writeUnder(held) { lostTo("ECONNRESET") })
            assertIs<End.PeerReset>(held.ours.write(bytesOf("more")).failure())
        }

    @Test
    fun aWriteCancelledByAResetAfterThePeerFinishedAnswersTheReset() =
        onBothSides { held ->
            assertIs<End.PeerReset>(
                writeUnder(held) {
                    peerFinished()
                    lostTo("ECONNRESET")
                },
            )
        }

    @Test
    fun aWriteCancelledByALossAnswersThatLoss() =
        onBothSides { held ->
            assertEquals(LossKind.PeerUnanswered, assertIs<End.Lost>(writeUnder(held) { lostTo("ETIMEDOUT") }).why)
            assertEquals(LossKind.PeerUnanswered, assertIs<End.Lost>(held.ours.write(bytesOf("more")).failure()).why)
        }

    @Test
    fun aWriteCancelledByOurAbortAnswersThatWeClosed() =
        onBothSides { held ->
            assertIs<End.WeClosed>(writeUnder(held) { ours.abort() })
        }

    /** Nothing told why: not a reset, and not a close of ours. */
    @Test
    fun aWriteCancelledForAReasonNobodyToldIsLostAndNoReset() =
        onBothSides { held ->
            assertIs<End.Lost>(writeUnder(held) { })
        }

    private companion object {
        val config = TcpConfig.client(TransportConfig.Default.leaked())
    }
}
