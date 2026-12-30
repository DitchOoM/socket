@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.PeerConnectionGone
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.clientUniIds
import com.ditchoom.http.h3.goAwayOf
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.uniSinks
import com.ditchoom.leakkit.leaked
import com.ditchoom.network.NetworkId
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.WireCode
import com.ditchoom.quic.PeerAnswering
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicPathEnds
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** What a call's last event was: the shared answer to "what became of this request". */
private sealed interface LastEvent {
    class Ended(
        val end: End,
        val headHeard: Boolean,
    ) : LastEvent

    class Unprocessed(
        val why: Failure,
    ) : LastEvent
}

private class Recorded(
    private val standing: () -> ConnectionStanding,
) : CallEvents {
    /** The connection's standing when the call heard its last event: a caller may ask for another connection from inside it. */
    val standingAtLast = CompletableDeferred<ConnectionStanding>()

    val started = CompletableDeferred<Unit>()
    val headCame = CompletableDeferred<Unit>()
    val last = CompletableDeferred<LastEvent>()
    private var heard = false

    /** How many last events came: exactly one is the contract. */
    var lastEvents = 0
        private set

    override fun started() {
        started.complete(Unit)
    }

    override fun requestMoved() = Unit

    override fun requestLeft() = Unit

    override fun requestStopped(code: EndCode) = Unit

    override fun head(response: ReceivedHead) {
        if (response.status.code < 200) return
        heard = true
        headCame.complete(Unit)
    }

    override fun piece(content: ByteSegments) = content.close()

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        lastEvents++
        standingAtLast.complete(standing())
        last.complete(LastEvent.Ended(end, heard))
    }

    override fun notProcessed(why: Failure) {
        lastEvents++
        standingAtLast.complete(standing())
        last.complete(LastEvent.Unprocessed(why))
    }
}

/** What the peer does to the request, and what the call must have come to, as the pool maps it (HTTP/2's REFUSED_STREAM and GOAWAY rows). */
private enum class Row(
    val peer: String,
    val connectionGoing: Boolean = false,
) {
    GoAwayBelowTheStream("a GOAWAY at the stream's own id: not processed", connectionGoing = true),
    GoAwayAboveTheStream("a GOAWAY above the stream's id: the request runs on"),
    RejectedReset("H3_REQUEST_REJECTED before any answer: not processed"),
    OtherResetBeforeAnswer("another reset before any answer: the call's end, sent"),
    ResetAfterHead("a reset after the head: the head is kept, the end is the reset"),
    ConnectionClosedBeforeTheHead("the connection closed before the request was begun: not processed"),
    ConnectionLostAfterTheHead("the connection lost with the request sent: the call's end, sent"),
}

class Http3LaneEndsTest {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun head(): RequestHead {
        val list = FieldList(BufferFactory.managed())
        list.add(FieldName("host"), "h.test")
        return RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http3, list)
    }

    private class Peer(
        val wire: PushedStream,
        val control: PushedStream,
        val lane: Http3Lane,
        val connection: Http3Connection,
        val calls: CoroutineScope,
        val quic: FakeQuicConnection,
    )

    private suspend fun <R> withPeer(block: suspend CoroutineScope.(Peer) -> R): R =
        coroutineScope {
            val control = PushedStream()
            control.push(listOf(Http3StreamType.CONTROL.toInt()) + H3Wire.frame(Http3Frame.Settings(emptyList())))
            val wire = PushedStream()
            val connection =
                FakeQuicConnection(
                    ArrayDeque(uniSinks(*clientUniIds)),
                    incoming = listOf(peerStream(3, control)),
                    bidi = ArrayDeque(listOf(FakeStream(0, wire))),
                )
            val http3 = bootstrapClient(this, connection, TransportConfig.Default.leaked())
            // The lane's own scope: its two watches never end by themselves, so the test ends it.
            val calls = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
            try {
                block(Peer(wire, control, Http3Lane(http3, calls, com.ditchoom.http.Scheme.Https).watching(), http3, calls, connection))
            } finally {
                calls.cancel()
                http3.close(Shutdown.Immediate)
                // The peer's control stream is the connection's life: its end lets the connection's scope finish.
                control.finish()
            }
        }

    private suspend fun run(row: Row): LastEvent =
        withPeer { p ->
            if (row == Row.ConnectionClosedBeforeTheHead) {
                // The peer's control stream ends: a critical stream closed is the connection's end (RFC 9114 §6.2.1).
                p.control.finish()
                p.connection.awaitEnd()
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events)
                return@withPeer events.last.await().also { assertGoing(events) }
            }
            val events = Recorded { p.lane.standing }
            p.lane.begin(head(), MessageContent.None, events)
            events.started.await()
            when (row) {
                Row.GoAwayBelowTheStream -> p.control.push(H3Wire.frame(Http3Frame.GoAway(0)))
                Row.GoAwayAboveTheStream -> {
                    p.control.push(H3Wire.frame(Http3Frame.GoAway(4)))
                    p.wire.push(H3Wire.headers(":status" to "200"))
                    p.wire.finish()
                }
                Row.RejectedReset -> p.wire.resetByPeer(Http3ErrorCode.REQUEST_REJECTED)
                Row.OtherResetBeforeAnswer -> p.wire.resetByPeer(Http3ErrorCode.INTERNAL_ERROR)
                Row.ResetAfterHead -> {
                    p.wire.push(H3Wire.headers(":status" to "200") + H3Wire.data("par"))
                    p.wire.resetByPeer(Http3ErrorCode.INTERNAL_ERROR)
                }
                Row.ConnectionLostAfterTheHead -> p.wire.lose()
                Row.ConnectionClosedBeforeTheHead -> Unit
            }
            events.last.await().also {
                if (row.connectionGoing) assertGoing(events)
            }
        }

    // The pool may ask for another connection from inside the last event: the dying one must not answer Open then.
    private suspend fun assertGoing(events: Recorded) {
        assertNotEquals(ConnectionStanding.Open, events.standingAtLast.await())
    }

    private fun codeOf(code: EndCode): Long = (code as WireCode).wire

    @Test
    fun aGoAwayAtTheStreamsIdIsNotProcessed() =
        recordedTest {
            val last = assertIs<LastEvent.Unprocessed>(run(Row.GoAwayBelowTheStream), Row.GoAwayBelowTheStream.peer)
            assertEquals(Http3ErrorCode.REQUEST_REJECTED, codeOf(assertIs<NotProcessed>(last.why).code))
        }

    /** The pool puts no new call on it, and need not wait for it; the one it carries goes on, and the server's answer makes it a connection as any. */
    @Test
    fun aConnectionWhoseServerDoesNotAnswerIsSuspectUntilItDoes() =
        recordedTest {
            withPeer { p ->
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events)
                events.started.await()
                val here = SocketAddress(IpAddress("192.0.2.1"), Port(4433))
                p.quic.answering.value =
                    PeerAnswering.NotSince(TestTimeSource().markNow(), QuicPathEnds(here, here, NetworkId.Unidentified))
                val suspect = assertIs<ConnectionStanding.Suspect>(p.lane.standing)
                assertTrue(
                    suspect.worthWaiting.raw <=
                        TransportConfig.Default.clock
                            .now()
                            .raw,
                )
                val sign = async(start = CoroutineStart.UNDISPATCHED) { p.lane.awaitSign() }
                assertFalse(sign.isCompleted)
                p.quic.answering.value = PeerAnswering.Yes
                assertEquals(ConnectionStanding.Open, p.lane.standing)
                sign.await()
                p.wire.push(H3Wire.headers(":status" to "200"))
                p.wire.finish()
                assertEquals(true, assertIs<LastEvent.Ended>(events.last.await()).headHeard)
            }
        }

    /** The request that runs beside the VPN gets its answer there; the connection is lent to no new call, which so dials under the rule. */
    @Test
    fun aConnectionBesideAVpnTakesNoNewCallAndFinishesTheOneItCarries() =
        recordedTest {
            withPeer { p ->
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events)
                events.started.await()
                assertEquals(ConnectionStanding.Open, p.lane.standing)
                p.quic.overtaken = true
                assertEquals(ConnectionStanding.Draining, p.lane.standing)
                p.wire.push(H3Wire.headers(":status" to "200"))
                p.wire.finish()
                assertEquals(true, assertIs<LastEvent.Ended>(events.last.await()).headHeard)
            }
        }

    @Test
    fun aGoAwayAboveTheStreamsIdLeavesTheRequestRunning() =
        recordedTest {
            val last = assertIs<LastEvent.Ended>(run(Row.GoAwayAboveTheStream), Row.GoAwayAboveTheStream.peer)
            assertEquals(End.PeerFinished, last.end)
        }

    @Test
    fun aRejectedResetIsNotProcessed() =
        recordedTest {
            val last = assertIs<LastEvent.Unprocessed>(run(Row.RejectedReset), Row.RejectedReset.peer)
            assertEquals(Http3ErrorCode.REQUEST_REJECTED, codeOf(assertIs<NotProcessed>(last.why).code))
        }

    @Test
    fun anotherResetBeforeAnAnswerIsTheCallsEndWithTheirCode() =
        recordedTest {
            val last = assertIs<LastEvent.Ended>(run(Row.OtherResetBeforeAnswer), Row.OtherResetBeforeAnswer.peer)
            assertEquals(Http3ErrorCode.INTERNAL_ERROR, codeOf(assertIs<End.PeerReset>(last.end).code))
            assertEquals(false, last.headHeard)
        }

    @Test
    fun aResetAfterTheHeadKeepsTheHeadAndEndsWithTheirCode() =
        recordedTest {
            val last = assertIs<LastEvent.Ended>(run(Row.ResetAfterHead), Row.ResetAfterHead.peer)
            assertEquals(Http3ErrorCode.INTERNAL_ERROR, codeOf(assertIs<End.PeerReset>(last.end).code))
            assertEquals(true, last.headHeard, "the head that came is kept")
        }

    /** `H3_REQUEST_REJECTED` after the head: the server acted on the request all the same, so the call has their reset, not "send it again". */
    @Test
    fun aRejectedResetAfterTheHeadIsTheCallsEndWithTheirCode() =
        recordedTest {
            withPeer { p ->
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events)
                events.started.await()
                p.wire.push(H3Wire.headers(":status" to "200") + H3Wire.data("par"))
                events.headCame.await()
                p.wire.resetByPeer(Http3ErrorCode.REQUEST_REJECTED)
                val last = assertIs<LastEvent.Ended>(events.last.await())
                assertEquals(Http3ErrorCode.REQUEST_REJECTED, codeOf(assertIs<End.PeerReset>(last.end).code))
            }
        }

    @Test
    fun aConnectionClosedBeforeTheCallWasBegunIsNotProcessed() =
        recordedTest {
            val last = assertIs<LastEvent.Unprocessed>(run(Row.ConnectionClosedBeforeTheHead), Row.ConnectionClosedBeforeTheHead.peer)
            assertIs<NotProcessed>(last.why)
        }

    @Test
    fun aConnectionLostWithTheRequestSentIsTheCallsEnd() =
        recordedTest {
            val last = assertIs<LastEvent.Ended>(run(Row.ConnectionLostAfterTheHead), Row.ConnectionLostAfterTheHead.peer)
            assertIs<End.Lost>(last.end)
            assertEquals(LossKind.IdleTimeout, assertIs<End.Lost>(last.end).why)
        }

    /** A call given up before its body ran still hears exactly one last event: nothing else would tell its caller. */
    @Test
    fun aCallLeftBeforeItsBodyRanHearsOneLastEventAndTheConnectionGoesIdle() =
        recordedTest {
            withPeer { p ->
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events).leave()
                withTimeout(5.seconds) { events.last.await() }.let { assertIs<LastEvent.Unprocessed>(it) }
                p.lane.abort()
                withTimeout(5.seconds) { p.lane.awaitEnd() }
                advanceUntilIdle()
                assertEquals(1, events.lastEvents, "one last event, and no second")
            }
        }

    /** The slot is counted where the call is begun: the connection's end waits for a call whose body has not run, and the call then ends. */
    @Test
    fun aCallBegunJustBeforeTheConnectionEndsIsCountedAndTheEndWaitsForIt() =
        recordedTest {
            withPeer { p ->
                val events = Recorded { p.lane.standing }
                val begun = p.lane.begin(head(), MessageContent.None, events)
                p.lane.abort()
                begun.leave()
                runCurrent()
                withTimeout(5.seconds) { p.lane.awaitEnd() }
                withTimeout(5.seconds) { events.last.await() }
                advanceUntilIdle()
                assertEquals(1, events.lastEvents, "one last event, and no second")
            }
        }

    /** The order a real app meets: the connection ended, the lane's scope was cancelled after it, and a call is begun then. */
    @Test
    fun aCallBegunOnAnEndedConnectionWhoseScopeWasCancelledHearsNotProcessedOnce() =
        recordedTest {
            withPeer { p ->
                p.control.finish()
                p.connection.awaitEnd()
                withTimeout(5.seconds) { p.lane.awaitEnd() }
                p.calls.cancel()
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events)
                runCurrent()
                assertIs<LastEvent.Unprocessed>(withTimeout(5.seconds) { events.last.await() })
                advanceUntilIdle()
                assertEquals(1, events.lastEvents, "one last event, and no second")
            }
        }

    /** A stream that ends a wait with a cancellation nobody named, as any backend may: the GOAWAY's id still says what became of the request. */
    @Test
    fun aRequestTheGoAwayRefusesIsNotProcessedWhateverItsStreamThrows() =
        recordedTest {
            for (thrown in listOf(CancellationException("unnamed"), PeerConnectionGone(QuicConnectionEnd.Network.Gone.NoNetwork))) {
                withPeer { p ->
                    val events = Recorded { p.lane.standing }
                    p.lane.begin(head(), MessageContent.None, events)
                    events.started.await()
                    p.wire.throwsWhenCancelled(thrown)
                    runCurrent()
                    p.control.push(H3Wire.frame(Http3Frame.GoAway(0)))
                    val last = assertIs<LastEvent.Unprocessed>(events.last.await(), "$thrown")
                    assertEquals(Http3ErrorCode.REQUEST_REJECTED, codeOf(assertIs<NotProcessed>(last.why).code))
                }
            }
        }

    /** The GOAWAY is read while the call's open waits for a stream: the stream it then gets is refused, and no byte of the head goes on it. */
    @Test
    fun aRequestWhoseStreamOpensAfterTheGoAwaySendsNothingAndIsNotProcessed() =
        recordedTest {
            withPeer { p ->
                p.quic.limitBidiStreamsTo(0)
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events)
                p.quic.opensWaiting.first { it == 1 }
                p.control.push(H3Wire.frame(Http3Frame.GoAway(0)))
                p.connection.goAway.first { it == goAwayOf(0L) }
                p.quic.grantBidiStream()
                assertIs<NotProcessed>(assertIs<LastEvent.Unprocessed>(events.last.await()).why)
                assertEquals(emptyList<Int>(), p.wire.written.toList(), "nothing of the request went out")
            }
        }

    /** RFC 9114 section 5.2: a server says GOAWAY twice, the second id lower: a request the first one covered is refused by the second. */
    @Test
    fun aSecondLowerGoAwayRefusesTheRequestTheFirstOneCovered() =
        recordedTest {
            withPeer { p ->
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events)
                events.started.await()
                p.control.push(H3Wire.frame(Http3Frame.GoAway(4)))
                p.connection.goAway.first { it == goAwayOf(4L) }
                runCurrent()
                assertEquals(0, events.lastEvents, "the first GOAWAY covers the request")
                p.control.push(H3Wire.frame(Http3Frame.GoAway(0)))
                assertIs<NotProcessed>(assertIs<LastEvent.Unprocessed>(events.last.await()).why)
            }
        }

    /** The head of a covered request and the GOAWAY are there at the same moment, in either order: the answer comes whole. */
    @Test
    fun aGoAwayBesideTheHeadOfACoveredRequestLeavesItsAnswerWhole() =
        recordedTest {
            for (goAwayFirst in listOf(true, false)) {
                withPeer { p ->
                    val events = Recorded { p.lane.standing }
                    p.lane.begin(head(), MessageContent.None, events)
                    events.started.await()
                    val goAway = H3Wire.frame(Http3Frame.GoAway(4))
                    if (goAwayFirst) p.control.push(goAway)
                    p.wire.push(H3Wire.headers(":status" to "200"))
                    if (!goAwayFirst) p.control.push(goAway)
                    p.connection.goAway.first { it == goAwayOf(4L) }
                    p.wire.push(H3Wire.data("bye"))
                    p.wire.finish()
                    val last = assertIs<LastEvent.Ended>(events.last.await(), "GOAWAY first: $goAwayFirst")
                    assertEquals(End.PeerFinished, last.end)
                    assertEquals(true, last.headHeard)
                }
            }
        }

    /** A server that began to answer acted on the request, whatever its GOAWAY says after: the call is not told it may be sent again. */
    @Test
    fun aRequestWhoseAnswerBeganIsNeverCalledUnprocessed() =
        recordedTest {
            withPeer { p ->
                val events = Recorded { p.lane.standing }
                p.lane.begin(head(), MessageContent.None, events)
                events.started.await()
                p.wire.push(H3Wire.headers(":status" to "200"))
                events.headCame.await()
                p.control.push(H3Wire.frame(Http3Frame.GoAway(0)))
                val last = assertIs<LastEvent.Ended>(events.last.await())
                assertEquals(Http3ErrorCode.REQUEST_REJECTED, codeOf(assertIs<End.PeerReset>(last.end).code))
            }
        }
}
