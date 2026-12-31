@file:OptIn(InternalIoApi::class, EngineApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.Default
import com.ditchoom.http.Status
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.Disposition
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.countedPool
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.peerStream
import com.ditchoom.io.Arrival
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.EngineApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Layer 1, the server's rows of the routing table (design §3.3; draft-ietf-webtrans-http3-17 §4, §4.6, §6): where a
 * client's WebTransport stream goes once its header is read, and what the client sees when it goes nowhere.
 */
class WebTransportServerRoutingTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val gone = WebTransportWire.WT_SESSION_GONE
    private val buffered = WebTransportWire.WT_BUFFERED_STREAM_REJECTED

    @Test
    fun aUniStreamForAnOpenSessionReachesItsHandlerWithTheBytesAfterItsHeader() =
        recordedTest {
            val rig = serverRig()
            val got = CompletableDeferred<List<Int>>()
            val session = open(rig.admitted(0), Handles(uni = { stream -> stream.read { got.complete(taken(this)) }.fold({ }, { }) }))
            val peer = ConnectStreamPeer().apply { send(uniHeader(0) + listOf(1, 2, 3)) }
            rig.arrive(peerStream(2, peer))

            assertEquals(listOf(1, 2, 3), got.await())
            session.connect.fin()
            rig.end()
        }

    @Test
    fun aBidiStreamForAnOpenSessionIsAnsweredOnItsOwnSendingDirection() =
        recordedTest {
            val rig = serverRig()
            val echoed = CompletableDeferred<Outcome<Unit, Failure>>()
            val session =
                open(
                    rig.admitted(0),
                    Handles { stream ->
                        stream.receive.read { echoed.complete(stream.send.write(unguarded())) }.fold({ }, { })
                        stream.closeWrite().fold({ }, { })
                    },
                )
            val peer = ConnectStreamPeer().apply { send(bidiHeader(0) + listOf(7, 8)) }
            rig.arrive(peerStream(4, peer))

            assertEquals(Outcome.Ok, echoed.await())
            runCurrent()
            assertEquals(
                listOf(EndpointDid.Wrote(listOf(7, 8), fin = false), EndpointDid.Finished),
                peer.did.take(2),
                "the answer and its end",
            )
            session.connect.fin()
            rig.end()
        }

    @Test
    fun aRequestStreamIsStillARequestWhenWebTransportIsOn() =
        recordedTest {
            val path = CompletableDeferred<String>()
            val rig =
                serverRig(
                    onRequest = {
                        path.complete(request.head.target.text)
                        respond(h3Head(Status(200)))
                    },
                )
            rig.arrive(peerStream(0, StalledStream(getRequest())))

            assertEquals("/", path.await())
            rig.end()
        }

    /** The 4.x `webTransport_uniStreamForAnUnknownSession_isResetWithNothingOutstanding`, CHANGED: held, then delivered. */
    @Test
    fun aStreamForASessionNotYetKnownIsHeldAndDeliveredOnceTheSessionOpens() =
        recordedTest {
            val rig = serverRig()
            val peer = ConnectStreamPeer().apply { send(uniHeader(4) + listOf(9)) }
            rig.arrive(peerStream(2, peer))
            advanceTimeBy(1.seconds)
            assertEquals(1, rig.holds.count, "the stream's CONNECT has not been seen: its handler waits for it")
            assertEquals(emptyList(), peer.did, "a held stream is not refused")

            val got = CompletableDeferred<List<Int>>()
            val session = open(rig.admitted(4), Handles(uni = { stream -> stream.read { got.complete(taken(this)) }.fold({ }, { }) }))

            assertEquals(listOf(9), got.await())
            assertEquals(0, rig.holds.count)
            session.connect.fin()
            rig.end()
        }

    /** The 4.x `webTransport_uniStreamForAnUnknownSession_isResetWithNothingOutstanding`, CHANGED: over the deadline. */
    @Test
    fun aStreamHeldPastTheReadDeadlineIsRejectedAsBufferedWithNothingOutstanding() =
        recordedTest {
            val chunks = countedPool()
            val rig = serverRig()
            val peer = StalledStream(uniHeader(4) + listOf(1, 2), chunks = chunks.pool)
            assertEquals(1, chunks.outstanding(), "sanity: the peer's chunk is the one buffer out")
            rig.arrive(peerStream(2, peer))
            advanceTimeBy(14.seconds)
            assertEquals(Disposition.Open, peer.disposition, "held within TransportConfig.readPolicy's 15 s")

            advanceTimeBy(2.seconds)
            assertEquals(Disposition.Reset(buffered), peer.disposition)
            assertEquals(0, rig.holds.count)
            assertEquals(0, chunks.outstanding(), "the bytes after the header the stream kept went with it")
            rig.end()
        }

    @Test
    fun aStreamPastTheHoldBoundIsRejectedAtOnce() =
        recordedTest {
            val rig = serverRig(holds = WebTransportStreamHolds(1u))
            val first = StalledStream(uniHeader(4))
            val second = StalledStream(uniHeader(8))
            rig.arrive(peerStream(2, first))
            rig.arrive(peerStream(6, second))
            runCurrent()

            assertEquals(Disposition.Open, first.disposition)
            assertEquals(Disposition.Reset(buffered), second.disposition, "one hold is all this connection gives")
            rig.end()
        }

    @Test
    fun aStreamForASessionThatEndedIsToldTheSessionIsGoneAtOnce() =
        recordedTest {
            val rig = serverRig()
            val session = open(rig.admitted(0), Handles())
            session.control.await()
            session.connect.fin()
            session.end.await()

            val late = StalledStream(uniHeader(0))
            rig.arrive(peerStream(2, late))
            runCurrent()
            assertEquals(Disposition.Reset(gone), late.disposition, "draft-17 §4: a closed session's id is valid, and §6 answers it")
            rig.end()
        }

    @Test
    fun aSessionIdThatIsNotAClientBidirectionalStreamClosesTheConnectionWithIdError() =
        recordedTest {
            val rig = serverRig()
            rig.arrive(peerStream(2, StalledStream(uniHeader(6))))

            assertEquals(Http3ErrorCode.ID_ERROR, rig.connection.closeErrorCode.await())
            rig.end()
        }

    @Test
    fun anOpenSessionKeepsTheStreamsNobodyAcceptedYetForTheAccepterThatComes() =
        recordedTest {
            val rig = serverRig()
            val session = open(rig.admitted(0))
            val control = session.control.await()
            val peer = ConnectStreamPeer().apply { send(uniHeader(0) + listOf(5)) }
            rig.arrive(peerStream(2, peer))
            runCurrent()
            assertEquals(0, rig.holds.count, "its session is there: it waits in it, for as long as the session lives")
            advanceTimeBy(60.seconds)
            assertEquals(emptyList(), peer.did, "and is not refused")

            val got = CompletableDeferred<List<Int>>()
            backgroundScope.launch {
                control.streams.acceptUniEach { arrival ->
                    (arrival as Arrival.Confirmed).stream.read { got.complete(taken(this)) }.fold({ }, { })
                }
            }
            assertEquals(listOf(5), got.await())
            session.connect.fin()
            rig.end()
        }

    @Test
    fun aHeldStreamGoesBackWhenTheConnectionEndsNotAtItsDeadline() =
        recordedTest {
            val rig = serverRig()
            val held = StalledStream(uniHeader(4))
            rig.arrive(peerStream(2, held))
            advanceTimeBy(1.seconds)
            rig.end()
            runCurrent()

            assertEquals(Disposition.Reset(buffered), held.disposition)
            assertTrue(currentTime < 15_000, "released at the connection's end, ${currentTime}ms in")
        }

    @Test
    fun wtStreamAsAFrameOnARequestStreamIsAConnectionError() =
        recordedTest {
            val rig = serverRig()
            rig.arrive(peerStream(0, StalledStream(getRequest() + bidiHeader(0))))

            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, rig.connection.closeErrorCode.await())
            rig.end()
        }

    @Test
    fun aHeldStreamWaitsForItsSessionForTheProtocolsWaitAndNoLonger() =
        recordedTest {
            // The transport's read policy is none by default; the hold's bound is HTTP/3's own, 15 s, and an app's read policy is not it.
            val rig = serverRig(config = TransportConfig.Default.leaked())
            val held = StalledStream(uniHeader(4))
            rig.arrive(peerStream(2, held))
            advanceTimeBy(14.seconds)
            assertEquals(Disposition.Open, held.disposition, "inside the protocol's wait the stream is still held")
            advanceTimeBy(2.seconds)

            assertIs<Disposition.Reset>(held.disposition)
            rig.end()
        }
}
