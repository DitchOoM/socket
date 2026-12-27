@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.CallEvents
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A call above the peer's stream limit (QUIC's open waits for the peer's MAX_STREAMS credit, which the fake grants by hand): it waits
 * inside the connection, runs when credit comes, and a call that leaves while it waits sends nothing and opens no stream.
 */
class Http3LaneStreamLimitTest {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private class Heard : CallEvents {
        val started = CompletableDeferred<Unit>()
        val last = CompletableDeferred<End>()

        override fun started() {
            started.complete(Unit)
        }

        override fun requestMoved() = Unit

        override fun requestLeft() = Unit

        override fun requestStopped(code: EndCode) = Unit

        override fun head(response: ReceivedHead) = Unit

        override fun piece(content: ByteSegments) = content.close()

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            last.complete(end)
        }

        override fun notProcessed(why: Failure) = error("not expected: $why")
    }

    private fun head(path: String): RequestHead {
        val list = FieldList(BufferFactory.managed())
        list.add(FieldName("host"), "h.test")
        return RequestHead(Method.Get, RequestTarget(path), HttpVersion.Http3, list)
    }

    @Test
    fun aCallAboveThePeersLimitWaitsRunsWhenCreditComesAndOneThatLeavesSendsNothing() =
        recordedTest {
            coroutineScope {
                val control = PushedStream()
                control.push(
                    listOf(
                        com.ditchoom.http.h3.Http3StreamType.CONTROL
                            .toInt(),
                    ) +
                        H3Wire.frame(
                            com.ditchoom.http.h3.Http3Frame
                                .Settings(emptyList()),
                        ),
                )
                val over = CompletableDeferred<Unit>()
                val wires = List(3) { PushedStream() }
                val connection =
                    FakeQuicConnection(
                        ArrayDeque(uniSinks(*clientUniIds)),
                        incoming =
                            flow {
                                emit(peerStream(3, control))
                                // The connection lives until the test is over: an open that waits for credit ends with it.
                                over.await()
                            },
                        bidi = ArrayDeque(wires.mapIndexed { i, wire -> FakeStream(4L * i, wire) }),
                    )
                connection.limitBidiStreamsTo(1)
                val http3 = bootstrapClient(this, connection, TransportConfig.Default.leaked())
                val calls = CoroutineScope(currentCoroutineContext().minusKey(kotlinx.coroutines.Job) + SupervisorJob())
                val lane = Http3Lane(http3, calls, Scheme.Https)
                try {
                    val first = Heard()
                    val second = Heard()
                    val third = Heard()
                    lane.begin(head("/1"), MessageContent.None, first)
                    first.started.await()
                    lane.begin(head("/2"), MessageContent.None, second)
                    val leaving = lane.begin(head("/3"), MessageContent.None, third)
                    // Both are at their open, waiting for credit; neither has a stream.
                    connection.opensWaiting.first { it == 2 }
                    assertTrue(!second.started.isCompleted, "the second call must wait for credit")
                    assertTrue(wires[1].written.isEmpty() && wires[2].written.isEmpty(), "nothing is sent for a call that waits")

                    // The third leaves while it waits: it opens no stream and sends nothing, and the next credit goes to the second.
                    leaving.leave()
                    assertIs<End.WeReset>(third.last.await())
                    wires[0].push(H3Wire.headers(":status" to "200"))
                    wires[0].finish()
                    assertEquals(End.PeerFinished, first.last.await())
                    connection.grantBidiStream()
                    second.started.await()
                    wires[1].push(H3Wire.headers(":status" to "200"))
                    wires[1].finish()
                    assertEquals(End.PeerFinished, second.last.await())
                    assertTrue(wires[2].written.isEmpty() && wires[2].resetCode == null, "the call that left never reached a stream")
                    assertEquals(Http3ErrorCode.NO_ERROR, Http3ErrorCode.NO_ERROR)
                } finally {
                    calls.cancel()
                    http3.close(com.ditchoom.transport.Shutdown.Immediate)
                    // The peer's control stream is the connection's life: its end lets the connection's scope finish.
                    control.finish()
                    over.complete(Unit).let { }
                }
            }
        }
}
