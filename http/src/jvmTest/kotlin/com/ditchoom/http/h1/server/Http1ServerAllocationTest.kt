@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h1.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h1.H1ServerSettings
import com.ditchoom.http.server.ContentClip
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.serving.ResponseBodyHandle
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.MachineHarness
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
 * What a content chunk and a kept-alive request cost the HTTP/1.1 server connection's io, on the thread that carries them, once warm, over a
 * scripted client: measured as `Http2ServerAllocationTest` measures HTTP/2's.
 */
class Http1ServerAllocationTest {
    private class Rig(
        val link: MachineHarness,
        val exchanges: Channel<Http1ServerExchange>,
    )

    private val ok = ResponseHead(Status.Ok, HttpVersion.Http11, Fields.Empty)

    private fun rig(parks: Boolean): Rig {
        val net = VirtualTransport(VirtualClock())
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withEndWork(Dispatchers.Unconfined))
        val exchanges = Channel<Http1ServerExchange>(Channel.UNLIMITED)
        val options =
            Http1ServedOptions(
                H1ServerSettings.Default,
                HttpServerOptions.Default.withWaits(
                    ServerWaits.Default
                        .withHead(Deadline.UntilClosed)
                        .withContent(Deadline.UntilClosed)
                        .withWrite(Deadline.UntilClosed)
                        .withIdle(Deadline.UntilClosed),
                ),
                Dispatchers.Unconfined,
            )
        CoroutineScope(Dispatchers.Unconfined).launch {
            owner.serveHttp1(net, options) {
                if (parks) {
                    exchanges.send(this as Http1ServerExchange)
                    awaitCancellation()
                } else {
                    respond(ok)
                }
            }
        }
        return Rig(net.open(), exchanges)
    }

    private fun wire(text: String): ReadBuffer {
        val buffer = BufferFactory.managed().allocate(text.length.bytes)
        buffer.writeText(text)
        buffer.resetForRead()
        return buffer
    }

    @Test
    fun aContentChunkReadThroughTheRequestBodyCostsNothing() =
        runBlocking {
            val rig = rig(parks = true)
            rig.link.feed("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n")
            val body =
                rig.exchanges
                    .receive()
                    .request.body
            val chunks = wire(("40\r\n" + "a".repeat(CHUNK_BYTES) + "\r\n").repeat(CHUNKS))

            // Written out twice: a suspend function of its own is a continuation for each call.
            repeat(WARM_UP) {
                chunks.position(0)
                rig.link.feed(chunks)
                repeat(CHUNKS) { body.read(atLeast = 1) { skip() }.fold({ }, { fail("no bytes: $it") }) }
            }
            val best =
                AllocationWindows.smallestOf {
                    repeat(ROUNDS) {
                        chunks.position(0)
                        rig.link.feed(chunks)
                        repeat(CHUNKS) { body.read(atLeast = 1) { skip() }.fold({ }, { fail("no bytes: $it") }) }
                    }
                }
            println("[h1 server read] $best B over ${ROUNDS * CHUNKS} chunks fed and read")
            assertEquals(0L, best, "a request content chunk fed and read allocates: a wrapper, a box or a copy per chunk")
        }

    @Test
    fun aResponseWriteTheLaneTakesAtOnceCostsNothing() =
        runBlocking {
            val rig = rig(parks = true)
            rig.link.feed("GET / HTTP/1.1\r\nHost: h\r\n\r\n")
            val lane = rig.exchanges.receive().lane
            assertTrue(lane.answer(ok, lane))
            val payload = BufferFactory.managed().allocate(CHUNK_BYTES.bytes)
            for (i in 0 until CHUNK_BYTES) payload.writeByte(i.toByte())
            val body = ResponseBodyHandle(lane, ContentClip.Pass)

            // Written out twice: a suspend function of its own is a continuation for each call.
            repeat(WARM_UP) {
                repeat(CHUNKS) {
                    payload.position(0)
                    payload.setLimit(CHUNK_BYTES)
                    body.write(payload).fold({ }, { fail("write failed: $it") })
                }
                rig.link.discardOutput()
            }
            val best =
                AllocationWindows.smallestOf {
                    repeat(ROUNDS) {
                        repeat(CHUNKS) {
                            payload.position(0)
                            payload.setLimit(CHUNK_BYTES)
                            body.write(payload).fold({ }, { fail("write failed: $it") })
                        }
                        rig.link.discardOutput()
                    }
                }
            println("[h1 server write] $best B over ${ROUNDS * CHUNKS} writes the lane took at once")
            assertEquals(0L, best, "a response write the lane took at once allocates: a continuation, a waiter or a wrapper")
        }

    /** As HTTP/2's exchange is measured: the handler's side is the test's own. */
    @Test
    fun aKeptAliveRequestAllocatesWhatItsHandlesAndHeadCost() =
        runBlocking {
            val rig = rig(parks = true)
            val best =
                requests(rig) {
                    val lane = (rig.exchanges.tryReceive().getOrNull() ?: fail("no exchange was handed out")).lane
                    if (!lane.answer(ok, MessageContent.None)) fail("already answered")
                    if (!lane.responded.isCompleted) fail("the response was not written")
                    lane.release()
                }
            println("[h1 server exchange] $best B a kept-alive request: head, handler, head-only answer")
            assertTrue(best <= EXCHANGE_MAX_BYTES, "a request allocates $best B, over the pinned $EXCHANGE_MAX_BYTES B")
        }

    /** And with a handler that answers by itself: its coroutine and the wait for its answer are in it. */
    @Test
    fun aKeptAliveRequestWithItsHandlersOwnAnswerIsPinned() =
        runBlocking {
            val best = requests(rig(parks = false)) { }
            println("[h1 server request] $best B a kept-alive request answered by its handler")
            assertTrue(best <= REQUEST_MAX_BYTES, "a request allocates $best B, over the pinned $REQUEST_MAX_BYTES B")
        }

    /** The bytes one request allocates, once warm. */
    private fun requests(
        rig: Rig,
        answer: () -> Unit,
    ): Double {
        val request = wire("GET / HTTP/1.1\r\nHost: h\r\n\r\n")

        fun one() {
            request.position(0)
            rig.link.feed(request)
            answer()
            if (rig.link.held != 0L) fail("the request was not read")
            rig.link.discardOutput()
        }
        repeat(WARM_UP) { one() }
        return AllocationWindows.smallestOf { repeat(ROUNDS) { one() } }.toDouble() / ROUNDS
    }

    private companion object {
        const val CHUNK_BYTES = 64
        const val CHUNKS = 64
        const val ROUNDS = 8
        const val WARM_UP = 400

        /** What one request allocates once warm: its lane and pipe, the head copy, the handler's coroutine, the exchange handle. HTTP/2 pins 3,928. */
        const val EXCHANGE_MAX_BYTES = 4_008.0

        /** [EXCHANGE_MAX_BYTES], and what the handler's own suspension costs. */
        const val REQUEST_MAX_BYTES = 4_168.0
    }
}
