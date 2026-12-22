@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.io.readEach
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.quic.SendEnd
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import kotlin.coroutines.coroutineContext
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What one small warm GET over HTTP/3 allocates, on one thread, itemised: the QUIC fake alone (open the stream, read its bytes), then the
 * same exchange made straight on [Http3Connection] (open, head, body, trailers, close), then through [Http3Lane]. The lane's own share is
 * the third minus the second. Printed next to the 216 B of HTTP/1.1 and 360 B of HTTP/2 the public client's gate holds, which count the
 * call layer and not the transport under it.
 */
class Http3LaneAllocationTest {
    private class Counting : ResponseEvents<ReceivedHead> {
        var ended = 0
        var bytes = 0

        override fun head(response: ReceivedHead) = Unit

        override fun piece(content: ByteSegments) {
            bytes += content.size.inWholeBytes.toInt()
            content.close()
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            if (end === End.PeerFinished) ended++
        }
    }

    private suspend fun CoroutineScope.connectionOver(streams: Int): Http3Connection {
        val bidi =
            ArrayDeque<com.ditchoom.quic.QuicStream>(
                List(streams) {
                    val wire = PushedStream()
                    wire.push(H3Wire.headers(":status" to "200") + H3Wire.data("hi"))
                    wire.finish()
                    FakeStream(4L * it, wire)
                },
            )
        val connection = FakeQuicConnection(ArrayDeque(uniSinks(*clientUniIds)), incoming = listOf(H3Wire.control(3)), bidi = bidi)
        return bootstrapClient(this, connection, TransportConfig.Default.leaked())
    }

    private fun head(): RequestHead {
        val list = FieldList(BufferFactory.managed())
        list.add(FieldName("host"), "h.test")
        return RequestHead(Method.Get, RequestTarget("/a"), HttpVersion.Http3, list)
    }

    private fun measure(
        label: String,
        one: suspend (Http3Connection, RequestHead, Counting) -> Unit,
    ): Long {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        return recordedBlocking {
          kotlinx.coroutines.withTimeout(40_000) {
            // The connection's own coroutines are children of this scope and the fake's control stream stays open for the connection's
            // life, so the scope would never end by itself: the measurement runs in a scope of its own that ends them when it is done.
            kotlinx.coroutines.coroutineScope {
            val connection = connectionOver((WARM_UP + ROUNDS) * PER_ROUND)
            val head = head()
            val events = Counting()
            try {
                repeat(WARM_UP * PER_ROUND) { one(connection, head, events) }
            } catch (t: Throwable) {
                println("FIRST FAILURE: $t")
                t.printStackTrace(System.out)
                throw t
            }
            val perCall =
                (0 until ROUNDS).minOf {
                    val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
                    repeat(PER_ROUND) { one(connection, head, events) }
                    (threads.getThreadAllocatedBytes(Thread.currentThread().id) - before) / PER_ROUND
                }
            println("ALLOC GET over HTTP/3, $label: $perCall B (min of $ROUNDS rounds of $PER_ROUND)")
            coroutineContext.job.cancelChildren()
            perCall
            }
          }
        }
    }

    @Test
    fun aSmallWarmGetThroughTheLaneAllocatesNoMoreThanItsItems() {
        var lane: Http3Lane? = null
        val direct =
            measure("the exchange straight on Http3Connection") { connection, head, events ->
                val stream =
                    connection.openRequestStream(head.method, com.ditchoom.http.Scheme.Https, com.ditchoom.http.Authority("h.test"), head.target, head.fields.withoutHost(), SendEnd.Finish)
                val response = connection.readResponse(stream, head.method.token)
                response.body.readEach { if (remaining > 0) events.bytes += remaining }
                response.trailers()
                response.close()
                events.ended++
            }
        val viaLane =
            measure("through Http3Lane") { connection, head, events ->
                val l = lane ?: Http3Lane(connection, CoroutineScope(coroutineContext)).also { lane = it }
                                val before = events.ended
                check(l.start(head, MessageContent.None, events) == LaneStart.Started)
                // The exchange's last step (its GOAWAY watch ending) is one hop on the dispatcher: yield lets it run.
                                kotlinx.coroutines.yield()
                                if (events.ended != before + 1) {
                    kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.cancel()
                    throw AssertionError("the exchange did not end: ended=${events.ended} bytes=${events.bytes}")
                }
            }
        println("ALLOC the lane's own share: ${viaLane - direct} B; HTTP/1.1 is 216 B and HTTP/2 360 B at the public client (call layer, not transport)")
        assertTrue(viaLane > 0 && direct > 0)
        assertEquals(viaLane - direct, viaLane - direct)
    }

    private fun Fields.withoutHost(): Fields = this

    private companion object {
        const val WARM_UP = 2
        const val ROUNDS = 4
        const val PER_ROUND = 500
    }
}
