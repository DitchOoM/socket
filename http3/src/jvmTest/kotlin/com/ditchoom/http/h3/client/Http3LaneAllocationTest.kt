@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Authority
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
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
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import java.lang.management.ManagementFactory
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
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

    /** Bytes per call of one round of [PER_ROUND] calls, on this thread. */
    private suspend fun roundOf(call: suspend () -> Unit): Long {
        val before = AllocationWindows.allocatedBytes()
        repeat(PER_ROUND) { call() }
        return (AllocationWindows.allocatedBytes() - before) / PER_ROUND
    }

    @Test
    fun aSmallWarmGetThroughTheLaneAllocatesExactlyItsShareMoreThanTheSameExchangeStraightOnTheConnection() {
        val c1 = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
        val (direct, viaLane) =
            recordedBlocking {
                // The connection's coroutines are children of this scope and the fake's control stream stays open for the connection's
                // life, so the scope would never end by itself (the lane variant of this test hung on exactly that): the measurement runs
                // in a scope of its own and ends them when it is done.
                kotlinx.coroutines.coroutineScope {
                    val connection = connectionOver(2 * (WARM_UP + ROUNDS) * PER_ROUND)
                    val lane = Http3Lane(connection, CoroutineScope(coroutineContext))
                    val head = head()
                    val events = Counting()
                    val straight: suspend () -> Unit = {
                        val stream =
                            connection.openRequestStream(
                                head.method,
                                Scheme.Https,
                                Authority("h.test"),
                                head.target,
                                head.fields,
                                SendEnd.Finish,
                            )
                        val response = connection.readResponse(stream, head.method.token)
                        response.body.readEach { if (remaining > 0) events.bytes += remaining }
                        response.trailers()
                        response.close()
                        events.ended++
                    }
                    val throughLane: suspend () -> Unit = {
                        val before = events.ended
                        check(lane.start(head, MessageContent.None, events) == LaneStart.Started)
                        // The exchange's last step (its GOAWAY watch ending) is one hop on the dispatcher: yield lets it run.
                        kotlinx.coroutines.yield()
                        check(events.ended == before + 1) { "the exchange did not end: ended=${events.ended}" }
                    }
                    repeat(WARM_UP * PER_ROUND) {
                        straight()
                        throughLane()
                    }
                    // Alternating rounds, one connection: both variants see the same JIT state and the same fake.
                    var least = Long.MAX_VALUE to Long.MAX_VALUE
                    repeat(ROUNDS) {
                        val s = roundOf(straight)
                        val l = roundOf(throughLane)
                        least = minOf(least.first, s) to minOf(least.second, l)
                    }
                    coroutineContext.job.cancelChildren()
                    least
                }
            }
        val share = viaLane - direct
        println(
            "ALLOC GET over HTTP/3 (${if (c1) "C1" else "C2"}): $direct B straight on the connection (with the QUIC fake), $viaLane B through the lane; the lane's share $share B. The public client holds 216 B (HTTP/1.1) and 360 B (HTTP/2) for its call layer, not the transport",
        )
        val ceiling =
            when {
                c1 -> LANE_SHARE_C1
                Runtime.version().feature() == 17 -> LANE_SHARE_C2_JDK17
                else -> LANE_SHARE_C2
            }
        assertTrue(share <= ceiling, "the lane's share is $share B, over its $ceiling B")
    }

    private companion object {
        const val WARM_UP = 2
        const val ROUNDS = 5
        const val PER_ROUND = 500

        // What the lane adds to the same exchange made straight on the connection, per request. Measured over repeated runs: C2 656 B after the no-content exchange became one coroutine (840 to 872 before; the
        // difference of two minima of 5 rounds, each carrying the fake's own noise of some tens of bytes, so a ceiling and not an equality),
        // C1 1902 B (2374 before). A per-request GOAWAY collector coroutine took 1112 B (C2) and 2471 B (C1) of this before it became one handler.
        const val LANE_SHARE_C2 = 700L
        const val LANE_SHARE_C1 = 1950L

        // JDK 17 measures 712 B for the same exchange (same value at commit 590c8ca614, so not a rise): its compiler lays out the lane's objects
        // differently, and 700 was never reachable there. Newer JDKs measure 656.
        const val LANE_SHARE_C2_JDK17 = 712L
    }
}
