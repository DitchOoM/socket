package com.ditchoom.http.h3

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * RFC 9204 §4.4.1: an acknowledgment of a stream whose sections the peer's encoder has already let go is a connection error, so
 * after a stream's Stream Cancellation nothing acknowledges it. Each order of the two is forced here. The cancellations a peer
 * that withholds credit keeps waiting cost one coroutine for the connection, whatever their number.
 */
class QpackAcknowledgeOrCancelTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val told = mutableListOf<QpackDecoderInstruction>()
    private val streamId = Http3StreamId(4L)
    private val cancelled = QpackDecoderInstruction.StreamCancellation(streamId)
    private val acknowledged = QpackDecoderInstruction.SectionAck(streamId)

    /** The decoder stream's credit: while a test holds it, a write waits before it is told. */
    private var credit = CompletableDeferred(Unit)

    private suspend fun driver(scope: CoroutineScope): QpackDecoderDriver {
        val driver = QpackDecoderDriver(QpackDecoder(4096), decoderStream(scope))
        driver.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096))
        driver.applyEncoderInstruction(QpackEncoderInstruction.InsertWithLiteralName("x-a", "1"))
        told.clear()
        return driver
    }

    private fun decoderStream(scope: CoroutineScope) =
        RecordingQpackDecoderStream(scope) {
            credit.await()
            told += it
        }

    private fun stream(
        driver: QpackDecoderDriver,
        id: Http3StreamId = streamId,
        peer: FakeStream = FakeStream(id.id, StalledStream(prefix = listOf(1, 2))),
    ): H3Stream = H3Stream.both(peer, FixtureBuffers, TransportConfig.Default.leaked(), abandoned = driver.abandonments)

    /** A section whose one field is insertion [needs] - 1. */
    private fun section(needs: Long = 1): PlatformBuffer {
        val section = FixtureBuffers.allocate(16.bytes)
        HandwrittenQpack.prefix(section, requiredInsertCount = needs, base = needs)
        HandwrittenQpack.integer(section, 0, prefixBits = 6, flags = 0x80)
        section.resetForRead()
        return section
    }

    private suspend fun QpackDecoderDriver.decodeOn(
        stream: H3Stream,
        needs: Long = 1,
    ) = decodeSection(section(needs), streamId, null, stream = Http3StreamReader(stream, StreamFrames.Message))

    private class Ending(
        val name: String,
        val end: suspend (H3Stream) -> Unit,
    )

    private val endings =
        listOf(
            Ending("caller cancelled") { it.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled) },
            Ending("response closed unread") { it.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.LeftUnread) },
            Ending("reset by this side") { it.reset(Http3ErrorCode.REQUEST_CANCELLED) },
            Ending("reset by the peer") { it.readMet(ScopedRead.End.PeerReset(QuicAppErrorCode(0x10c))) },
            Ending("cut by a GOAWAY") {
                val flights = RequestsInFlight()
                it.joinFlight(flights)
                flights.cutAll(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
            },
        )

    @Test
    fun aSectionDecodedAfterItsStreamWasAbandonedIsNotAcknowledged() =
        recordedTest {
            for (ending in endings) {
                val driver = driver(this)
                val stream = stream(driver)
                ending.end(stream)
                assertEquals(1, driver.decodeOn(stream).size, ending.name)
                assertEquals(listOf<QpackDecoderInstruction>(cancelled), told, ending.name)
            }
        }

    @Test
    fun aCancellationThatWaitsForCreditIsFollowedByNoAcknowledgment() =
        recordedTest {
            for (ending in endings) {
                val driver = driver(this)
                val stream = stream(driver)
                credit = CompletableDeferred()
                ending.end(stream)
                val decoding = async(start = CoroutineStart.UNDISPATCHED) { driver.decodeOn(stream) }
                credit.complete(Unit)
                decoding.await()
                testScheduler.runCurrent()
                assertEquals(listOf<QpackDecoderInstruction>(cancelled), told, ending.name)
            }
        }

    @Test
    fun anAcknowledgmentAlreadyBeingWrittenIsFollowedByTheCancellation() =
        recordedTest {
            for (ending in endings) {
                val driver = driver(this)
                val stream = stream(driver)
                credit = CompletableDeferred()
                val decoding = async(start = CoroutineStart.UNDISPATCHED) { driver.decodeOn(stream) }
                ending.end(stream)
                credit.complete(Unit)
                decoding.await()
                testScheduler.runCurrent()
                assertEquals(listOf(acknowledged, cancelled), told, ending.name)
            }
        }

    /**
     * The peer stopped the request's content (STOP_SENDING): that ends what this side sends, not its reading. The answer's section is
     * acknowledged, and only a reset of the answer lets the stream's sections go.
     */
    @Test
    fun aStopOfTheContentCancelsNothingUntilTheAnswerIsReset() =
        recordedTest {
            val driver = driver(this)
            val peer = FakeStream(streamId.id, StalledStream(prefix = listOf(1, 2)))
            val stream = stream(driver, peer = peer)
            peer.send.refuseWith = Gone.PeerStopped(QuicAppErrorCode(Http3ErrorCode.INTERNAL_ERROR))
            val content = section(1)
            val stop =
                assertFailsWith<Http3TransportException> {
                    Http3StreamWriter.writeBody(stream, content, Http3DataPiece(), SendEnd.More, stream.writePolicy)
                }
            assertTrue(stream.isStopByPeer(stop))
            assertEquals(1, driver.decodeOn(stream).size)
            assertEquals(listOf<QpackDecoderInstruction>(acknowledged), told)
            stream.readMet(ScopedRead.End.PeerReset(QuicAppErrorCode(Http3ErrorCode.INTERNAL_ERROR)))
            assertEquals(listOf(acknowledged, cancelled), told)
        }

    /**
     * The peer's FIN was read as the section waited, so no reset follows the caller's cancel: the section is kept for the next read, and the
     * cancellation is owed once the reader is released.
     */
    @Test
    fun aBlockedSectionOfAFinishedStreamIsCancelledWithItsRequest() =
        recordedTest {
            val driver = driver(this)
            val stream = stream(driver, peer = FakeStream(streamId.id, ScriptedPeer(emptyList())))
            val reader = Http3StreamReader(stream, StreamFrames.Message)
            val decoding = launch(start = CoroutineStart.UNDISPATCHED) { driver.decodeSection(section(2), streamId, null, stream = reader) }
            testScheduler.runCurrent()
            decoding.cancelAndJoin()
            testScheduler.runCurrent()
            assertEquals(listOf<QpackDecoderInstruction>(), told, "the section is kept for the next read")
            reader.release()
            stream.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
            testScheduler.runCurrent()
            assertEquals(listOf<QpackDecoderInstruction>(cancelled), told)
        }

    /** The same, for a section decoded and cancelled as its acknowledgment waited for credit. */
    @Test
    fun aSectionWhoseAcknowledgmentWasCutIsCancelled() =
        recordedTest {
            val driver = driver(this)
            val stream = stream(driver)
            stream.readMet(ScopedRead.End.PeerFinished)
            credit = CompletableDeferred()
            val decoding = launch(start = CoroutineStart.UNDISPATCHED) { driver.decodeOn(stream) }
            decoding.cancelAndJoin()
            credit.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(listOf<QpackDecoderInstruction>(cancelled), told)
        }

    @Test
    fun abandonedStreamsShareOneWriterWhileThePeerWithholdsCredit() =
        recordedTest {
            val connection = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
            val driver = driver(connection)
            credit = CompletableDeferred()
            val ids = List(100) { Http3StreamId(4L * it) }
            for (id in ids) stream(driver, id).reset(Http3ErrorCode.REQUEST_CANCELLED)
            assertEquals(1, connection.coroutineContext[Job]!!.children.count { it.isActive }, "coroutines that wait for credit")
            credit.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(ids.map<Http3StreamId, QpackDecoderInstruction> { QpackDecoderInstruction.StreamCancellation(it) }, told)
            assertEquals(0, connection.coroutineContext[Job]!!.children.count { it.isActive }, "nothing owed, nobody waits")
            connection.cancel()
        }

    /** What is owed while the peer withholds credit has an end, which ends the connection, once; a peer that gives some is owed any number, one after the other. */
    @Test
    fun aPeerThatIsOwedTooManyCancellationsEndsItsConnection() =
        recordedTest {
            val connection = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
            val decoderStream = decoderStream(connection)
            credit = CompletableDeferred()

            fun letsGo(count: Int) = repeat(count) { decoderStream.abandoned(StreamSections(Http3StreamId(4L * it))) }
            letsGo(MOST_CANCELLATIONS_OWED)
            testScheduler.runCurrent()
            assertEquals(emptyList(), decoderStream.endedWith)
            credit.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(MOST_CANCELLATIONS_OWED, told.size, "all of them are told once there is credit")
            letsGo(MOST_CANCELLATIONS_OWED + 1)
            testScheduler.runCurrent()
            assertEquals(emptyList(), decoderStream.endedWith, "each is written as it comes")

            credit = CompletableDeferred()
            letsGo(MOST_CANCELLATIONS_OWED + 10)
            testScheduler.runCurrent()
            assertEquals<List<Http3Violation>>(
                listOf(Http3Violation.Abuse.TooManyCancellationsOwed(MOST_CANCELLATIONS_OWED)),
                decoderStream.endedWith,
            )
            credit.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(0, connection.coroutineContext[Job]!!.children.count { it.isActive }, "nobody waits")
            connection.cancel()
        }

    /** The peer stopped the decoder stream: what is owed on it is dropped, the connection's scope goes on, and the writer ends. */
    @Test
    fun aDecoderStreamThePeerStoppedFailsNobody() =
        recordedTest {
            val connection = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val stopped = Http3TransportException(Http3TransportFailure.Gone.PeerStopped(Http3StreamId(6), QuicAppErrorCode(1)))
            var tried = 0
            val decoderStream =
                RecordingQpackDecoderStream(connection) {
                    tried++
                    throw stopped
                }
            repeat(3) { decoderStream.abandoned(StreamSections(Http3StreamId(4L * it))) }
            assertEquals(3, tried)
            assertEquals(true, connection.isActive)
            assertEquals(0, connection.coroutineContext[Job]!!.children.count { it.isActive })
            connection.cancel()
        }

    private suspend fun serverClosesWith(requestsLetGo: Int): Long? =
        coroutineScope {
            val decoderOut = FakeSend(11L, ScriptedPeer(emptyList()))
            decoderOut.writeGate = CompletableDeferred()
            // The stream's type goes; the first cancellation waits, and the others behind it.
            decoderOut.gateAfterValues = 1
            val sinks: ArrayDeque<QuicSendStream> = uniSinks(3L, 7L)
            sinks.addLast(decoderOut)
            val config = TransportConfig.Default.leaked()
            val connection =
                FakeQuicConnection(
                    sinks,
                    List(
                        requestsLetGo,
                    ) { peerStream(4L * it, ScriptedPeer(listOf(listOf(1)), PeerEnd.Reset(Http3ErrorCode.REQUEST_CANCELLED))) },
                )
            val server = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val serving =
                server.launch {
                    Http3ServerConnection(
                        server,
                        QuicLink(connection, config),
                        config.inCallersSteps(),
                        4096.bytes,
                        onRequest = { respond(h3Head(Status.Ok)) },
                    ).serve()
                }
            serving.join()
            repeat(3) { kotlinx.coroutines.yield() }
            server.cancel()
            connection.closeErrorCode.let { if (it.isCompleted) it.await() else null }
        }

    @Test
    fun aServersConnectionEndsOnceItOwesTooManyCancellations() =
        recordedTest {
            assertEquals(null, serverClosesWith(MOST_CANCELLATIONS_OWED))
            assertEquals(Http3ErrorCode.EXCESSIVE_LOAD, serverClosesWith(MOST_CANCELLATIONS_OWED + 1))
        }

    /** The server refuses a request past its last GOAWAY before it looks at it; what the client's encoder referenced for it is let go too. */
    @Test
    fun aRequestRefusedAfterTheGoAwayIsCancelledToo() =
        recordedTest {
            val decoderOut = ScriptedPeer(emptyList())
            val sinks: ArrayDeque<QuicSendStream> = uniSinks(3L, 7L)
            sinks.addLast(FakeSend(11L, decoderOut))
            val config = TransportConfig.Default.leaked()
            val request = StalledStream(prefix = listOf(1, 2))
            coroutineScope {
                lateinit var server: Http3ServerConnection
                val connection =
                    FakeQuicConnection(
                        sinks,
                        incoming =
                            flow {
                                server.stopAccepting()
                                emit(peerStream(0, request))
                            },
                    )
                server =
                    Http3ServerConnection(
                        this,
                        QuicLink(connection, config),
                        config.inCallersSteps(),
                        4096.bytes,
                        onRequest = { respond(h3Head(Status.Ok)) },
                    )
                server.serve()
            }
            // The stream's type, then Stream Cancellation of stream 0 (01, a 6-bit id).
            assertEquals(listOf(Http3StreamType.QPACK_DECODER.toInt(), 0x40), decoderOut.written)
        }
}
