package com.ditchoom.websocket

import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A send counts the bytes it holds toward `Limits.maxQueuedSendBytes` from the moment it is placed until the session's lane runs it
 * (`SendOp.sendBytes`): a send that would pass the bound answers `Busy(Queue)` at once, nothing of it is queued, and the send that was taken
 * still goes out whole. The lane is held back by the test's own dispatcher (the sends are made before it ever runs), so no sleeps and no
 * race: the bound is met by order, not by speed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WsQueuedSendBytesTest {
    private val request = WsRequest("example.com", "/echo")
    private val limits = WebSocket.DefaultLimits.withMaxQueuedSendBytes(1000.bytes)

    @Test
    fun aSendThatWouldPassTheQueuedBoundAnswersBusyAndTheTakenOneStillGoesOut() =
        runTest(timeout = 5.seconds) {
            val transport = VirtualTransport(VirtualClock())
            val second = CompletableDeferred<Outcome<Unit, Failure>>()
            val third = CompletableDeferred<Outcome<Unit, Failure>>()
            val run =
                async(start = CoroutineStart.UNDISPATCHED) {
                    WebSocket.connect(transport, request, WsCloseCode.Decoder, limits) { ws ->
                        // The lane of the session has not run yet: what is placed waits, and its bytes count.
                        val first = async(start = CoroutineStart.UNDISPATCHED) { ws.send("a".repeat(600)) }
                        second.complete(ws.send("b".repeat(600)))
                        first.await()
                        // The first has been run by the lane: its bytes no longer wait, so there is room again.
                        third.complete(ws.send("c".repeat(600)))
                    }
                }
            try {
                assertTrue(second.isCompleted, "the second send answered while the first still waited for the lane")
                val failure = second.await().fold({ error("taken: 600 B and 600 B pass a bound of 1000 B") }, { it })
                assertIs<Busy>(failure)
                assertEquals(BusyKind.Queue, failure.what)
                testScheduler.runCurrent()
                val h = transport.open()
                h.feed(switching(h.written()))
                h.room(1 shl 16)
                assertTrue(third.await().fold({ true }, { false }), "a send after the lane took the first one was refused")
                val texts = parseClientFrames(h.writtenBytes().toBytes()).filter { it.opcode == 1 }.map { it.payload.decodeToString() }
                assertEquals(
                    listOf("a".repeat(600), "c".repeat(600)),
                    texts,
                    "the refused send went out nowhere; the taken ones went out whole",
                )
                h.feed(serverFrame(8, closePayload(1000)).buffer())
                h.finish()
                run.await()
            } finally {
                run.cancel()
            }
        }
}
