package com.ditchoom.websocket

import com.ditchoom.io.message.MessageLimit
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reading a message piece by piece allocates nothing per piece in steady state: the machine keeps each piece without a copy, the
 * inbox hands it over, the reader lends it, and giving it back wakes the lane, which offers the next, all on one thread here so every
 * piece is already there when the reader asks (a parked reader costs a continuation, once per park, which is not a per-piece cost of
 * the read). Run under C2 (`jvmTest`) and under C1 only (`jvmTestC1`), like the other gate. What one message costs (the outcome, the
 * block) is the same whatever its length, so the figure is the slope: the allocation of a long message less that of a short one,
 * over the pieces between them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WsPiecesAllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun message(pieces: Int): ByteArray {
        var wire = ByteArray(0)
        for (i in 0 until pieces) wire += serverFrame(if (i == 0) 2 else 0, ByteArray(64) { it.toByte() }, fin = i == pieces - 1)
        return wire
    }

    @Test
    fun readingPiecesAllocatesNothingPerPiece() =
        runTest(UnconfinedTestDispatcher()) {
            val transport = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20)
            val ws = CompletableDeferred<WebSocket>()
            val done = CompletableDeferred<Unit>()
            val run =
                async {
                    WebSocket.connect(transport, WsRequest("example.com", "/g")) { socket ->
                        ws.complete(socket)
                        done.await()
                    }
                }
            val h = transport.open()
            h.feed(switching(h.written()))
            h.room(1 shl 20)
            h.discardOutput()
            val socket = ws.await()
            val self = Thread.currentThread().id
            var pieces = 0L
            val read: suspend ReceivedMessage.() -> Unit = {
                readEach {
                    pieces++
                    skip()
                }
            }

            suspend fun least(count: Int): Long {
                val wire = message(count)
                val buffers = Array(ROUNDS + WARMUP) { wire.buffer() }
                var least = Long.MAX_VALUE
                for ((i, b) in buffers.withIndex()) {
                    h.feed(b)
                    val before = threads.getThreadAllocatedBytes(self)
                    socket.receive(MessageLimit.Default, read)
                    val used = threads.getThreadAllocatedBytes(self) - before
                    if (i >= WARMUP) least = minOf(least, used)
                }
                return least
            }
            try {
                repeat(2) {
                    least(LONG) // the JIT's first compiles, the class loads
                    least(SHORT)
                }
                val short = least(SHORT)
                val long = least(LONG)
                h.assertNothingKept()
                println("pieces gate: $SHORT pieces $short B, $LONG pieces $long B per message")
                val perPiece = (long - short).toDouble() / (LONG - SHORT)
                assertTrue(pieces > 0)
                assertEquals(0.0, perPiece, "B per piece, a message of $SHORT pieces took $short B and one of $LONG took $long B")
                assertTrue(long < LONG, "$long B for $LONG pieces is a byte a piece or more")
            } catch (e: Throwable) {
                // A failed gate must not leave the connection for runTest to wait on.
                done.complete(Unit)
                h.lose()
                run.cancel()
                throw e
            }
            done.complete(Unit)
            h.room(1 shl 20)
            h.feed(serverFrame(8, closePayload(1000)).buffer())
            h.finish()
            run.await()
        }

    private companion object {
        const val SHORT = 200
        const val LONG = 1000
        const val WARMUP = 40
        const val ROUNDS = 12
    }
}
