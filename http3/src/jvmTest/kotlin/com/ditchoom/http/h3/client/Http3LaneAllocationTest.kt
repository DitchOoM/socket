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
 * the third minus the second. Both totals have a limit. Printed next to the 216 B of HTTP/1.1 and 360 B of HTTP/2 the public client's gate
 * holds, which count the call layer and not the transport under it.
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

    /** [PER_ROUND] calls, through a function of their own: the calls keep the shape (and the allocation) the limits were measured with. */
    private suspend fun callsOf(
        windows: AllocationWindows.Tally,
        call: suspend () -> Unit,
    ) {
        windows.window { repeat(PER_ROUND) { call() } }
    }

    @Test
    fun aSmallWarmGetThroughTheLaneAndTheSameExchangeStraightOnTheConnectionAllocateNoMoreThanTheyMeasure() {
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
                    val straightWindows = AllocationWindows.Tally()
                    val laneWindows = AllocationWindows.Tally()
                    repeat(ROUNDS) {
                        callsOf(straightWindows, straight)
                        callsOf(laneWindows, throughLane)
                    }
                    coroutineContext.job.cancelChildren()
                    straightWindows.smallest / PER_ROUND to laneWindows.smallest / PER_ROUND
                }
            }
        val share = viaLane - direct
        println(
            "ALLOC GET over HTTP/3 (${if (c1) "C1" else "C2"}): $direct B straight on the connection (with the QUIC fake), $viaLane B through the lane; the lane's share $share B. The public client holds 216 B (HTTP/1.1) and 360 B (HTTP/2) for its call layer, not the transport",
        )
        val limit =
            when {
                c1 -> C1
                Runtime.version().feature() == 17 -> C2_JDK17
                Runtime.version().feature() == 21 -> C2_JDK21
                System.getProperty("os.arch") == "aarch64" -> C2
                else -> C2_X64
            }
        assertTrue(
            viaLane <= limit.throughLane && direct <= limit.straight,
            "a GET allocates $viaLane B through the lane (limit ${limit.throughLane} B) and $direct B straight on the connection (limit ${limit.straight} B)",
        )
    }

    /** The most bytes one GET allocates, the QUIC fake's among them. */
    private class Limit(
        val straight: Long,
        val throughLane: Long,
    )

    private companion object {
        // As many rounds as C2 needs to be done: with 2 the last measured round of JDK 17 still held what a late compile saved, or did not.
        const val WARM_UP = 10
        const val ROUNDS = 5
        const val PER_ROUND = 500

        // Each of the two totals has its limit, and so their difference, the lane's share, is held as well. The share alone was the limit once:
        // it went from 656 B to 680 B when the straight exchange came to need 24 B less and the one through the lane as much as before.
        // C2 removes other objects of the same exchange in each JDK, and in JDK 25 one of 24 B more on arm64 than on x64, so each has the figures
        // it measures. JDK 21, JDK 17 and C1 measure the same on both.
        val C2 = Limit(straight = 8344, throughLane = 9024)
        val C2_X64 = Limit(straight = 8368, throughLane = 9048)
        val C2_JDK21 = Limit(straight = 8464, throughLane = 9144)
        val C2_JDK17 = Limit(straight = 8520, throughLane = 9256)
        val C1 = Limit(straight = 9072, throughLane = 10998)
    }
}
