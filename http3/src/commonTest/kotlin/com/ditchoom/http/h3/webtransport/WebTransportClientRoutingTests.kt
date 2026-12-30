package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.Default
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.Disposition
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.OpenCriticalStream
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.ThenPeer
import com.ditchoom.http.h3.countedPool
import com.ditchoom.http.h3.peerStream
import com.ditchoom.io.Arrival
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Layer 1, the client's rows of the routing table (design §3.3) and the six client ports of the 4.x fake-rig tests
 * (design §1.2): a server's WebTransport stream, the one the client takes before the CONNECT is answered included.
 */
class WebTransportClientRoutingTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val buffered = WebTransportWire.WT_BUFFERED_STREAM_REJECTED

    /** Port: a server bidi stream that says nothing is abandoned by name at the head deadline; the connection serves on. */
    @Test
    fun aStalledPeerBidiStreamIsAbandonedByName_andTheConnectionSurvives() =
        recordedTest {
            val (rig, client) = clientRig()
            val stalled = StalledStream(emptyList())
            rig.arrive(peerStream(1, stalled))
            advanceTimeBy(16.seconds)

            assertEquals(Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED), stalled.disposition)
            assertNull(client.connectionErrorOrNull, "one stalled stream is not the connection's error")
            val got = CompletableDeferred<List<Int>>()
            val session = open(rig.admitted(0), Handles(uni = { it.read { got.complete(taken(this)) } }))
            rig.arrive(peerStream(3, ConnectStreamPeer().apply { send(uniHeader(0) + listOf(4)) }))
            assertEquals(listOf(4), got.await(), "the connection still routes WebTransport streams")
            session.connect.fin()
            rig.end()
        }

    /** Port: the stall inside the session id; the bytes the stream kept go back to the pool with it. */
    @Test
    fun aWebTransportBidiStreamStallingInsideItsSessionIdReleasesTheProcessor() =
        recordedTest {
            val chunks = countedPool()
            val (rig, client) = clientRig()
            // Signal 0x41 (varint 0x40 0x41), then 0x40: the first byte of a two-byte session id, then silence.
            val stalled = StalledStream(listOf(0x40, 0x41, 0x40), chunks = chunks.pool)
            rig.arrive(peerStream(1, stalled))
            advanceTimeBy(16.seconds)

            assertEquals(0, chunks.outstanding())
            assertEquals(Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED), stalled.disposition)
            assertNull(client.connectionErrorOrNull)
            rig.end()
        }

    /** Port: the peer resets inside the session id; nothing is kept, and our half of the stream is reset too. */
    @Test
    fun aPeerResettingAWebTransportBidiStreamMidSessionIdReleasesTheProcessor() =
        recordedTest {
            val chunks = countedPool()
            val (rig, client) = clientRig()
            val reset = StalledStream(listOf(0x40, 0x41, 0x40), chunks = chunks.pool, then = ThenPeer.Resets)
            rig.arrive(peerStream(1, reset))
            runCurrent()

            assertEquals(0, chunks.outstanding())
            assertEquals(Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED), reset.disposition)
            assertNull(client.connectionErrorOrNull)
            rig.end()
        }

    /** Port: the server opens a uni stream as the CONNECT reaches it; it is held for the session, not refused. */
    @Test
    fun aServerUniStreamOpenedAsTheConnectArrivesReachesTheSession() =
        recordedTest {
            val (rig, _) = clientRig()
            val session = rig.admitted(0) // tabled before the CONNECT's HEADERS leave
            val early = ConnectStreamPeer().apply { send(uniHeader(0) + "hi".map { it.code }) }
            rig.arrive(peerStream(3, early))
            runCurrent()
            assertEquals(1, rig.holds.count, "the 2xx has not arrived: the stream's handler waits")
            assertEquals(emptyList(), early.did)

            val got = CompletableDeferred<List<Int>>()
            val opened = open(session, Handles(uni = { it.read { got.complete(taken(this)) } }))
            assertEquals("hi".map { it.code }, got.await())
            opened.connect.fin()
            rig.end()
        }

    /**
     * The app's handler is registered before the CONNECT is answered (the session object is in its hands first) and the server's
     * stream arrives in between: the stream is held while the session is Pending, and the session being Open is the change that
     * lets it through. Registering the handler was the only change signalled, so the stream waited for one that had passed.
     */
    @Test
    fun aStreamHeldWhilePendingReachesAHandlerRegisteredBeforeTheConnectWasAnswered() =
        recordedTest {
            val (rig, _) = clientRig()
            val session = rig.admitted(0)
            val got = CompletableDeferred<List<Int>>()
            launch { session.streams.acceptUniEach { (it as Arrival.Confirmed).stream.read { got.complete(taken(this)) } } }
            runCurrent()
            rig.arrive(peerStream(3, ConnectStreamPeer().apply { send(uniHeader(0) + "hi".map { it.code }) }))
            runCurrent()
            assertEquals(1, rig.holds.count, "the 2xx has not arrived: the stream waits though a handler is in place")

            val opened = open(session)
            runCurrent()
            assertTrue(got.isCompleted, "the session opened: the held stream reaches the handler")
            assertEquals("hi".map { it.code }, got.await())
            opened.connect.fin()
            rig.end()
        }

    /** Port: the same for a server bidi stream. */
    @Test
    fun aServerBidiStreamOpenedAsTheConnectArrivesReachesTheSession() =
        recordedTest {
            val (rig, _) = clientRig()
            val session = rig.admitted(0)
            val early = ConnectStreamPeer().apply { send(bidiHeader(0) + "hi".map { it.code }) }
            rig.arrive(peerStream(1, early))
            runCurrent()
            assertEquals(1, rig.holds.count)

            val got = CompletableDeferred<List<Int>>()
            val opened = open(session, Handles { it.receive.read { got.complete(taken(this)) } })
            assertEquals("hi".map { it.code }, got.await())
            opened.connect.fin()
            rig.end()
        }

    /**
     * Port, CHANGED: a refused CONNECT rejects the streams held for its session with `WT_BUFFERED_STREAM_REJECTED`
     * (draft-17 §4.6), not an HTTP/3 code, and the session leaves the table: a later stream naming it is rejected at once.
     */
    @Test
    fun aRefusedConnectResetsTheStreamsItsSessionWasHandedAndUntablesIt() =
        recordedTest {
            val (rig, client) = clientRig()
            val session = rig.admitted(0)
            val early = StalledStream(uniHeader(0))
            rig.arrive(peerStream(3, early))
            runCurrent()

            session.notEstablished(H3Stream.both(FakeStream(0, ConnectStreamPeer()), FixtureBuffers, TransportConfig.Default.leaked()))
            runCurrent()
            assertEquals(Disposition.Reset(buffered), early.disposition)
            assertEquals(0, rig.sessions.size)

            val late = StalledStream(uniHeader(0))
            rig.arrive(peerStream(7, late))
            runCurrent()
            assertEquals(Disposition.Reset(buffered), late.disposition, "session 0 never was: its id is refused at once")
            assertNull(client.connectionErrorOrNull)
            rig.end()
        }

    @Test
    fun aServerBidiStreamWithoutTheSignalIsAStreamCreationError() =
        recordedTest {
            val (rig, _) = clientRig()
            rig.arrive(peerStream(1, StalledStream(getRequest())))

            assertEquals(Http3ErrorCode.STREAM_CREATION_ERROR, rig.connection.closeErrorCode.await())
            rig.end()
        }

    @Test
    fun wtStreamAsAFrameOnTheControlStreamIsAConnectionError() =
        recordedTest {
            val (rig, client) = clientRig()
            val settings = Http3Frame.Settings(listOf(Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L)))
            rig.arrive(peerStream(3, OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + wireOf(settings) + bidiHeader(0))))

            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, rig.connection.closeErrorCode.await())
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, client.awaitConnectionError().errorCode)
            rig.end()
        }
}
