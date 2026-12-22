@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What a DATA chunk and an exchange cost the HTTP/2 server connection's io, on the thread that carries them, once warm, over a scripted
 * client. The handler's side is the test's own: each handler hands its exchange out and parks, so the reads and writes measured are the
 * lane's and the pipe's, not a handler's continuation. `jvmAllocationC1Test` runs them all with C2 off.
 *
 * Reads: a request's DATA frame goes from the link's receive chunk to the handler's block as a piece of that memory, 0 B. Writes: the
 * response's own buffer is lent to the lane, framed where it lies and let go of by the link; a write the lane took at once allocates 0 B.
 */
class Http2ServerAllocationTest {
    private class Rig(
        val peer: Http2ClientPeer,
        val owner: ConnectionScope,
        val exchanges: Channel<ServerExchangeHandle>,
    )

    private val ok = ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)

    private suspend fun rig(window: Long = 1L shl 20): Rig {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val exchanges = Channel<ServerExchangeHandle>(Channel.UNLIMITED)
        val options = Http2ServerOptions.Default.withDispatcher(Dispatchers.Unconfined).withWorkers(Dispatchers.Unconfined)
        CoroutineScope(Dispatchers.Unconfined).launch {
            owner.serveHttp2(net, options) {
                exchanges.send(this as ServerExchangeHandle)
                awaitCancellation()
            }
        }
        val peer = Http2ClientPeer(net.open())
        peer.hello(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to window)
        // The connection's own window: a gigabyte more than the protocol's first 65,535.
        peer.windowUpdate(0, 1 shl 30)
        return Rig(peer, owner, exchanges)
    }

    @Test
    fun aDataChunkReadThroughTheRequestBodyCostsNothing() =
        runBlocking {
            val rig = rig()
            rig.peer.request(1, "POST")
            val exchange = rig.exchanges.receive()
            val frames = rig.peer.prebuiltData(stream = 1, bytes = CHUNK_BYTES, count = CHUNKS)
            val body = exchange.request.body
            var chunks = 0
            repeat(WARM_UP) {
                frames.position(0)
                rig.peer.feed(frames)
                repeat(CHUNKS) { body.read(atLeast = 1) { skip() }.fold({ chunks++ }, { fail("no bytes: $it") }) }
                rig.peer.discard()
            }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) {
                    frames.position(0)
                    rig.peer.feed(frames)
                    repeat(CHUNKS) { body.read(atLeast = 1) { skip() }.fold({ chunks++ }, { fail("no bytes: $it") }) }
                    rig.peer.discard()
                }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            println("[h2 server read] $best B over ${ROUNDS * CHUNKS} DATA chunks fed and read ($chunks read in all)")
            assertTrue(chunks >= (WARM_UP + ROUNDS) * CHUNKS)
            assertEquals(0L, best, "a request DATA chunk fed and read allocates: a wrapper, a box or a copy per chunk")
            exchange.lane.askReset(H2Code.Cancel)
        }

    @Test
    fun aResponseWriteTheLaneTakesAtOnceCostsNothing() =
        runBlocking {
            val rig = rig(window = Int.MAX_VALUE.toLong())
            rig.peer.request(1, "GET", end = true)
            val exchange = rig.exchanges.receive()
            val lane = exchange.lane
            assertTrue(lane.answer(ok, lane))
            val payload = BufferFactory.managed().allocate(CHUNK_BYTES.bytes)
            for (i in 0 until CHUNK_BYTES) payload.writeByte(i.toByte())
            val body = ResponseBodyHandle(lane, com.ditchoom.http.server.ContentClip.Pass)
            repeat(WARM_UP) {
                repeat(CHUNKS) {
                    payload.position(0)
                    payload.setLimit(CHUNK_BYTES)
                    body.write(payload).fold({ }, { fail("write failed: $it") })
                }
                rig.peer.discard()
            }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) {
                    repeat(CHUNKS) {
                        payload.position(0)
                        payload.setLimit(CHUNK_BYTES)
                        body.write(payload).fold({ }, { fail("write failed: $it") })
                    }
                    rig.peer.discard()
                }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            println("[h2 server write] $best B over ${ROUNDS * CHUNKS} writes the lane took at once")
            assertEquals(0L, best, "a response write the lane took at once allocates: a continuation, a waiter or a wrapper")
            lane.askReset(H2Code.Cancel)
        }

    @Test
    fun anExchangeOnAWarmConnectionAllocatesWhatItsHandlesAndHeadCost() =
        runBlocking {
            val rig = rig()
            val total = WARM_UP + AllocationWindows.WINDOWS * ROUNDS
            // Each stream's whole request, built before anything is measured.
            val requests = Array(total) { rig.peer.prebuiltRequest(stream = 2 * it + 1) }
            var next = 0
            var seen = 0

            fun one() {
                rig.peer.feed(requests[next++])
                val exchange = rig.exchanges.tryReceive().getOrNull() ?: fail("no exchange was handed out")
                val lane = exchange.lane
                if (!lane.answer(ok, com.ditchoom.http.MessageContent.None)) fail("already answered")
                rig.peer.discard()
                rig.peer.discard()
                if (!lane.responded.isCompleted) fail("the response was not written")
                lane.release()
                seen++
            }
            repeat(WARM_UP) { one() }
            var best = Long.MAX_VALUE
            repeat(AllocationWindows.WINDOWS) {
                val before = AllocationWindows.allocatedBytes()
                repeat(ROUNDS) { one() }
                best = minOf(best, AllocationWindows.allocatedBytes() - before)
            }
            println(
                "[h2 server exchange] ${best.toDouble() / ROUNDS} B an exchange: request head, handler, head-only answer ($seen exchanges)",
            )
            assertTrue(
                best <= EXCHANGE_MAX_BYTES * ROUNDS,
                "an exchange allocates ${best.toDouble() / ROUNDS} B, over the pinned $EXCHANGE_MAX_BYTES B",
            )
        }

    private companion object {
        const val CHUNK_BYTES = 64
        const val CHUNKS = 64
        const val ROUNDS = 8
        const val WARM_UP = 400

        /**
         * What one exchange allocates once warm: the stream's lane and pipe, the head copy, the handler's coroutine, the exchange handle.
         * 3,928 B: 8 B over the 3,920 before, for the pipe's one stored field (the end its direction had when the lane let go of a piece),
         * so that a written piece is not reported as failed when a reset arrives before the writer runs again.
         */
        const val EXCHANGE_MAX_BYTES = 3_928L
    }
}
