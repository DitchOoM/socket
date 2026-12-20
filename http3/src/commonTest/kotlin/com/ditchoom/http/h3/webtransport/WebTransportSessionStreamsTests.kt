package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeReceive
import com.ditchoom.http.h3.FakeSend
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.SeamReceiveStream
import com.ditchoom.http.h3.ValueSend
import com.ditchoom.http.h3.peerStream
import com.ditchoom.io.Deadline
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamOrigin
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.StreamRoomWait
import com.ditchoom.quic.handleStreams
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Layer 1, a session's own streams (draft-ietf-webtrans-http3-17 §4.2-§4.4, §6): that a stream's header leaves with its
 * first value, in one send,
 * how the application's 32-bit codes map, and that the session's end reaches every stream as `WT_SESSION_GONE`.
 */
class WebTransportSessionStreamsTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val gone = WebTransportWire.WT_SESSION_GONE
    private val code0x1e7 = WebTransportWire.toHttp3ErrorCode(0x1e7)

    @Test
    fun anOpenedBidiStreamSendsItsSignalAndSessionIdInFrontOfItsFirstValueInOneSend() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val sessions = testSessions(FakeQuicConnection(bidi = ArrayDeque(listOf(FakeStream(8, peer)))))
            val session = open((sessions.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session)
            val stream = assertIs<WebTransportStreamOpen.Opened<WebTransportStream>>(session.control.await().openStream()).stream

            assertEquals(emptyList(), peer.did, "nothing goes at the open")
            assertEquals(WebTransportWrite.Written, stream.send.write(buffer(1)))
            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(bidiHeader(4) + 1, fin = false)), peer.did, "header and value in one send")
            assertEquals(WebTransportWrite.Written, stream.send.write(buffer(2)))
            assertEquals(EndpointDid.Wrote(listOf(2), fin = false), peer.did.last(), "the header goes once")
            session.connect.fin()
        }

    @Test
    fun anOpenedUniStreamSendsItsTypeAndSessionIdInFrontOfItsFirstEncodedValue() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val sessions = testSessions(FakeQuicConnection(outgoing = ArrayDeque(listOf<QuicSendStream>(ValueSend(2, peer)))))
            val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
            val send = assertIs<WebTransportStreamOpen.Opened<WebTransportSendStream>>(session.control.await().openSendStream()).stream

            assertEquals(emptyList(), peer.did, "nothing goes at the open")
            assertEquals(WebTransportWrite.Written, send.write(0x0102, TwoBytes, SendEnd.Finish))
            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0) + listOf(1, 2), fin = true)), peer.did)
            assertEquals(0, session.core.streams.liveCount, "the finishing send took the stream's one direction out")
            session.connect.fin()
        }

    @Test
    fun aTrySendCarriesTheHeaderOnceAndLaterTriesSendTheValueAlone() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val sessions = testSessions(FakeQuicConnection(outgoing = ArrayDeque(listOf<QuicSendStream>(ValueSend(2, peer)))))
            val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
            val send = (session.control.await().openSendStream() as WebTransportStreamOpen.Opened).stream

            assertEquals(WebTransportSend.Queued, send.trySend(0x0304, TwoBytes))
            assertEquals(WebTransportSend.Queued, send.trySend(buffer(5)))
            assertEquals(
                listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0) + listOf(3, 4), fin = false), EndpointDid.Wrote(listOf(5), fin = false)),
                peer.did,
            )
            session.connect.fin()
        }

    @Test
    fun finishingAStreamThatSentNothingSendsItsHeaderWithTheFin() =
        recordedTest {
            val peers = listOf(ConnectStreamPeer(), ConnectStreamPeer())
            val sessions =
                testSessions(
                    FakeQuicConnection(outgoing = ArrayDeque(listOf<QuicSendStream>(ValueSend(2, peers[0]), ValueSend(6, peers[1])))),
                )
            val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
            val control = session.control.await()
            val finished = (control.openSendStream() as WebTransportStreamOpen.Opened).stream
            val tried = (control.openSendStream() as WebTransportStreamOpen.Opened).stream

            assertEquals(WebTransportWrite.Written, finished.finish())
            assertEquals(WebTransportSend.Queued, tried.tryFinish())
            for (peer in peers) assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0), fin = true)), peer.did)
            assertEquals(0, session.core.streams.liveCount)
            session.connect.fin()
        }

    @Test
    fun aFirstWriteLargerThanOneValueSendsTheHeaderWithItsFirstPieceAndLeavesTheCallersBufferWhereItWas() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val quic = ValueSend(2, peer).apply { valueMaxBytes = 4 }
            val sessions = testSessions(FakeQuicConnection(outgoing = ArrayDeque(listOf<QuicSendStream>(quic))))
            val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
            val send = (session.control.await().openSendStream() as WebTransportStreamOpen.Opened).stream
            val bytes = buffer(1, 2, 3, 4, 5)

            assertEquals(WebTransportWrite.Written, send.write(bytes, SendEnd.Finish))
            val header = uniHeader(0)
            val piece = 4 - header.size
            assertEquals(
                listOf<EndpointDid>(
                    EndpointDid.Wrote(header + listOf(1, 2, 3, 4, 5).take(piece), fin = false),
                    EndpointDid.Wrote(listOf(1, 2, 3, 4, 5).drop(piece), fin = true),
                ),
                peer.did,
            )
            assertEquals(0, bytes.position())
            assertEquals(5, bytes.limit())
            session.connect.fin()
        }

    @Test
    fun aSecondSendWhileTheFirstCarriesTheHeaderIsASecondSenderEvenAfterTheQueueTookTheFirst() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val quic = ValueSend(2, peer)
            val sessions = testSessions(FakeQuicConnection(outgoing = ArrayDeque(listOf<QuicSendStream>(quic))))
            val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
            val send = (session.control.await().openSendStream() as WebTransportStreamOpen.Opened).stream
            val raced = mutableListOf<WebTransportSend>()
            // The core gave its sender back with the first value queued; the first call has not answered yet.
            quic.afterTaken = {
                quic.afterTaken = {}
                raced += send.trySend(buffer(9))
            }

            assertEquals(WebTransportSend.Queued, send.trySend(buffer(1)))
            assertEquals(listOf<WebTransportSend>(WebTransportNotNow.SenderBusy), raced)
            assertEquals(WebTransportSend.Queued, send.trySend(buffer(2)))
            assertEquals(
                listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0) + 1, fin = false), EndpointDid.Wrote(listOf(2), fin = false)),
                peer.did,
            )
            session.connect.fin()
        }

    @Test
    fun aRefusedFirstSendLeavesTheHeaderOwedToTheNext() =
        recordedTest {
            val peer = ConnectStreamPeer()
            // The header and one byte fit; the header and two do not.
            val max = uniHeader(0).size + 1
            val quic = ValueSend(2, peer).apply { valueMaxBytes = max }
            val sessions = testSessions(FakeQuicConnection(outgoing = ArrayDeque(listOf<QuicSendStream>(quic))))
            val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
            val send = (session.control.await().openSendStream() as WebTransportStreamOpen.Opened).stream

            assertEquals(WebTransportNeverThis.TooLarge((max + 1).bytes, max.bytes), send.trySend(0x0102, TwoBytes))
            assertEquals(WebTransportNeverThis.TooLarge((max + 1).bytes, max.bytes), send.write(0x0102, TwoBytes))
            assertEquals(emptyList(), peer.did)
            assertEquals(WebTransportSend.Queued, send.trySend(buffer(7)))
            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0) + 7, fin = false)), peer.did)
            assertEquals(1, session.core.streams.liveCount, "too large ended nothing")
            session.connect.fin()
        }

    @Test
    fun anEncoderThatThrowsOnTheFirstSendLeavesTheHeaderOwed() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val sessions = testSessions(FakeQuicConnection(outgoing = ArrayDeque(listOf<QuicSendStream>(ValueSend(2, peer)))))
            val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
            val send = (session.control.await().openSendStream() as WebTransportStreamOpen.Opened).stream

            assertFailsWith<IllegalStateException> { send.trySend(0, Throwing) }
            assertEquals(WebTransportSend.Queued, send.trySend(buffer(7)))
            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0) + 7, fin = false)), peer.did)
            session.connect.fin()
        }

    @Test
    fun aFullQueueIsOneAnswerPerStreamAndItsWaitAnswersInWebTransportsTerms() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val session = open(core)
            session.control.await()
            val stopped = Gone.PeerStopped(QuicAppErrorCode(gone))
            val send =
                ValueSend(3, ConnectStreamPeer()).apply {
                    trySendRefusal = NotNow.WindowFull(StreamRoomWait { stopped })
                }
            val adopted = (core.streams.adopt(RawStream.SendOnly(send)) as StreamAdoption.Adopted).stream
            val stream = WebTransportSendStream(send, adopted, HeaderDue.Clear)

            val full = assertIs<WebTransportNotNow.WindowFull>(stream.trySend(buffer(1)))
            assertSame(full, stream.trySend(buffer(1)), "the answer is made once")
            assertEquals(1, core.streams.liveCount)
            assertEquals(WebTransportGone.PeerStopped(WebTransportStreamCode.SessionGone), full.awaitRoom())
            assertEquals(0, core.streams.liveCount, "an over direction leaves the session")
            session.connect.fin()
        }

    @Test
    fun framesAreReceivedWholeAndDecodedInPlaceAndAnOversizedOneIsBroken() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val session = open(core)
            session.control.await()
            val peer = ConnectStreamPeer().apply { send(listOf(2, 0xA, 0xB, 1, 0xC, 9)) }
            val receive = receiveOf(core, FakeReceive(3, peer))

            assertEquals(listOf(0xA, 0xB), receive.read(LengthPrefixed, LengthPrefixed, 8.bytes) { it }.fold<Any>({ it }, { it }))
            assertEquals(listOf(0xC), receive.read(LengthPrefixed, 8.bytes).fold<Any>({ it }, { it }))
            assertEquals(
                WebTransportRead.Broken(QuicFrameFailure.Oversized(10.bytes, 8.bytes)),
                receive.read(LengthPrefixed, LengthPrefixed, 8.bytes) { it }.fold<Any>({ it }, { it }),
            )
            assertEquals(0, core.streams.liveCount, "a broken frame ends the receiving direction")
            session.connect.fin()
        }

    @Test
    fun theSessionsEndResetsAndStopsEveryStreamWithSessionGoneAndTheirCallsAnswerIt() =
        recordedTest {
            val opened = ConnectStreamPeer()
            val rig = serverRig(bidi = listOf(FakeStream(1, opened)))
            val handed = CompletableDeferred<WebTransportStream>()
            val release = CompletableDeferred<Unit>()
            val session =
                open(
                    rig.admitted(0),
                    Handles {
                        handed.complete(it as WebTransportStream)
                        release.await()
                    },
                )
            val control = session.control.await()
            val mine = (control.openStream() as WebTransportStreamOpen.Opened).stream
            val incoming = ConnectStreamPeer().apply { send(bidiHeader(0)) }
            rig.arrive(peerStream(4, incoming))
            val theirs = handed.await()
            assertEquals(2, session.core.streams.liveCount)

            session.connect.fin()
            runCurrent()
            val end = WebTransportSessionEnd.ByPeer(WebTransportClose.Clean)
            assertEquals(SessionState.Ended(end), session.core.state())
            for (peer in listOf(opened, incoming)) {
                assertEquals(
                    listOf<EndpointDid>(EndpointDid.Reset(gone)),
                    peer.did.filterNot {
                        it is EndpointDid.Wrote
                    },
                    "no read is out: what QUIC holds stays readable",
                )
            }
            assertEquals(WebTransportGone.SessionEnded(end), mine.send.write(buffer(1)))
            assertEquals(WebTransportRead.End.SessionEnded(end), theirs.receive.read { this }.fold({ it }, { it }))
            assertEquals(WebTransportRead.End.SessionEnded(end), mine.receive.read { this }.fold({ it }, { it }))
            for (peer in listOf(opened, incoming)) {
                assertEquals(
                    listOf(EndpointDid.Reset(gone), EndpointDid.Stopped(gone)),
                    peer.did.filterNot { it is EndpointDid.Wrote },
                    "a read that finds nothing held stops the stream",
                )
            }
            assertEquals(WebTransportStreamOpen.SessionEnded(end), control.openStream(), "draft-17 §6: no new stream")
            assertEquals(0, session.core.streams.liveCount)
            release.complete(Unit)
            rig.end()
        }

    @Test
    fun theSessionsEndDoesNotResetADirectionWhoseFinQuicTook() =
        recordedTest {
            val finished = ConnectStreamPeer()
            val unfinished = ConnectStreamPeer()
            val rig = serverRig(bidi = listOf(FakeStream(1, finished), FakeStream(2, unfinished)))
            val handed = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val session =
                open(
                    rig.admitted(0),
                    Handles {
                        handed.complete(Unit)
                        release.await()
                    },
                )
            val control = session.control.await()
            val done = (control.openStream() as WebTransportStreamOpen.Opened).stream
            val open = (control.openStream() as WebTransportStreamOpen.Opened).stream
            // The answer to a write with a FIN is the promise: QUIC took the bytes and the FIN, and delivers them.
            assertEquals(WebTransportWrite.Written, done.send.write(buffer(7), SendEnd.Finish))
            assertEquals(WebTransportWrite.Written, open.send.write(buffer(8)))

            // The close arrives before the peer has read what was promised.
            session.connect.fin()
            runCurrent()
            assertEquals(
                listOf<EndpointDid>(EndpointDid.Wrote(bidiHeader(0) + 7, fin = true)),
                finished.did.filterNot { it is EndpointDid.Stopped },
                "a RESET_STREAM would make the peer drop the 7 and its FIN that it already holds",
            )
            assertEquals(
                listOf<EndpointDid>(EndpointDid.Wrote(bidiHeader(0) + 8, fin = false), EndpointDid.Reset(gone)),
                unfinished.did.filterNot { it is EndpointDid.Stopped },
                "a direction still open is aborted, as the draft asks",
            )
            release.complete(Unit)
            rig.end()
        }

    @Test
    fun whatArrivedOnAStreamBeforeTheSessionEndedIsReadThenItsFinNotTheSessionsEnd() =
        recordedTest {
            val rig = serverRig()
            val handed = CompletableDeferred<WebTransportStream>()
            val release = CompletableDeferred<Unit>()
            val session =
                open(
                    rig.admitted(0),
                    Handles {
                        handed.complete(it as WebTransportStream)
                        release.await()
                    },
                )
            // The peer's bytes and its FIN are in QUIC; nobody has read them when its close arrives.
            val incoming = ConnectStreamPeer().apply { send(bidiHeader(0)) }
            rig.arrive(peerStream(4, incoming))
            val theirs = handed.await()
            incoming.send(listOf(7))
            incoming.fin()
            session.connect.fin()
            runCurrent()
            val end = WebTransportSessionEnd.ByPeer(WebTransportClose.Clean)
            assertEquals(SessionState.Ended(end), session.core.state())

            val first = theirs.receive.read { List(remaining) { readByte().toInt() } }.fold({ it }, { fail("bytes first, got $it") })
            assertEquals(listOf(7), first, "what arrived is readable after the session's end")
            assertEquals(WebTransportRead.End.PeerFinished, theirs.receive.read { this }.fold({ fail("no more bytes") }, { it }))
            release.complete(Unit)
            rig.end()
        }

    @Test
    fun aStreamTheSessionsEndCutAnswersTheBytesThatArrivedAndThenTheSessionsEnd() =
        recordedTest {
            val rig = serverRig()
            val handed = CompletableDeferred<WebTransportStream>()
            val release = CompletableDeferred<Unit>()
            val session =
                open(
                    rig.admitted(0),
                    Handles {
                        handed.complete(it as WebTransportStream)
                        release.await()
                    },
                )
            val incoming = ConnectStreamPeer().apply { send(bidiHeader(0)) }
            rig.arrive(peerStream(4, incoming))
            val theirs = handed.await()
            incoming.send(listOf(7))
            session.connect.fin()
            runCurrent()
            val end = WebTransportSessionEnd.ByPeer(WebTransportClose.Clean)

            val first = theirs.receive.read { List(remaining) { readByte().toInt() } }.fold({ it }, { fail("bytes first, got $it") })
            assertEquals(listOf(7), first)
            assertEquals(WebTransportRead.End.SessionEnded(end), theirs.receive.read { this }.fold({ fail("no more bytes") }, { it }))
            assertEquals(listOf<EndpointDid>(EndpointDid.Stopped(gone)), incoming.did.filterNot { it is EndpointDid.Wrote }.takeLast(1))
            release.complete(Unit)
            rig.end()
        }

    /**
     * The CI case, forced: a read is parked; QUIC then holds the stream's bytes (and its FIN) and the session's close in one
     * pass, and the session's end is seen BEFORE the loop wakes the reader. The read must still answer what QUIC holds.
     */
    private suspend fun TestScope.endSeenBeforeTheParkedReaderWoke(
        fin: Boolean,
        read: suspend (WebTransportReceiveStream) -> WebTransportRead<List<Int>>,
    ): Triple<WebTransportRead<List<Int>>, WebTransportRead<List<Int>>, ConnectStreamPeer> {
        val rig = serverRig()
        val release = CompletableDeferred<Unit>()
        // The session's block is still running: the app is not done with the session.
        val session = open(rig.admitted(0), HoldsAfterEnd(release))
        val core = session.core
        session.control.await()
        val peer = ConnectStreamPeer()
        val receive = receiveOf(core, FakeReceive(3, peer))
        peer.holdUntilTurn()
        val first = async { read(receive) }
        runCurrent()
        assertEquals(1, peer.reads, "the read is parked")
        // One pass of the loop: the bytes, the FIN and the close are in QUIC; the session's end is processed first.
        peer.send(listOf(1, 7))
        if (fin) peer.fin()
        core.settle(WebTransportSessionEnd.ByPeer(WebTransportClose.Clean))
        runCurrent()
        val answered = first.await()
        val second = async { read(receive) }
        runCurrent()
        val next = second.await()
        release.complete(Unit)
        rig.end()
        return Triple(answered, next, peer)
    }

    private val seven = listOf(7)
    private val peerEnd = WebTransportSessionEnd.ByPeer(WebTransportClose.Clean)

    private suspend fun bytesOf(receive: WebTransportReceiveStream): WebTransportRead<List<Int>> =
        receive.read { List(remaining) { readByte().toInt() } }

    private suspend fun frameOf(receive: WebTransportReceiveStream): WebTransportRead<List<Int>> =
        receive.read(LengthPrefixed, LengthPrefixed, 8.bytes) { it }

    @Test
    fun aParkedReadStillAnswersTheBytesAndFinQuicHeldWhenTheSessionsEndCameFirst() =
        recordedTest {
            val (first, second, peer) = endSeenBeforeTheParkedReaderWoke(fin = true, ::bytesOf)
            assertEquals(listOf(1, 7), first.fold<Any>({ it }, { it }))
            assertEquals(WebTransportRead.End.PeerFinished, second.fold<Any>({ it }, { it }))
            assertEquals(0, peer.did.count { it is EndpointDid.Stopped }, "nothing was stopped: the stream was not empty")
        }

    @Test
    fun aParkedReadStillAnswersTheBytesQuicHeldAndThenTheSessionsEndWhenThereIsNoFin() =
        recordedTest {
            val (first, second, peer) = endSeenBeforeTheParkedReaderWoke(fin = false, ::bytesOf)
            assertEquals(listOf(1, 7), first.fold<Any>({ it }, { it }))
            assertEquals(WebTransportRead.End.SessionEnded(peerEnd), second.fold<Any>({ it }, { it }))
            assertEquals(1, peer.did.count { it is EndpointDid.Stopped }, "stopped once, after it was found empty")
        }

    @Test
    fun aParkedReceiveStillAnswersTheFrameAndFinQuicHeldWhenTheSessionsEndCameFirst() =
        recordedTest {
            val (first, second, _) = endSeenBeforeTheParkedReaderWoke(fin = true, ::frameOf)
            assertEquals(seven, first.fold<Any>({ it }, { it }))
            assertEquals(WebTransportRead.End.PeerFinished, second.fold<Any>({ it }, { it }))
        }

    @Test
    fun aParkedReceiveStillAnswersTheFrameQuicHeldAndThenTheSessionsEndWhenThereIsNoFin() =
        recordedTest {
            val (first, second, _) = endSeenBeforeTheParkedReaderWoke(fin = false, ::frameOf)
            assertEquals(seven, first.fold<Any>({ it }, { it }))
            assertEquals(WebTransportRead.End.SessionEnded(peerEnd), second.fold<Any>({ it }, { it }))
        }

    @Test
    fun aParkedReadThatFindsNothingHeldIsStoppedAndAnswersTheSessionsEnd() =
        recordedTest {
            val rig = serverRig()
            val release = CompletableDeferred<Unit>()
            val session = open(rig.admitted(0), HoldsAfterEnd(release))
            val core = session.core
            session.control.await()
            val peer = ConnectStreamPeer()
            val receive = receiveOf(core, FakeReceive(3, peer))
            peer.holdUntilTurn()
            val parked = async { bytesOf(receive) }
            runCurrent()
            core.settle(peerEnd)
            runCurrent()
            assertEquals(WebTransportRead.End.SessionEnded(peerEnd), parked.await().fold<Any>({ it }, { it }))
            assertEquals(listOf<EndpointDid>(EndpointDid.Stopped(gone)), peer.did)
            release.complete(Unit)
            rig.end()
        }

    @Test
    fun whenTheAppIsDoneWithTheSessionWhatNobodyReadIsStoppedAndGivenBack() =
        recordedTest {
            val unread = ConnectStreamPeer()
            val rig = serverRig(bidi = listOf(FakeStream(1, unread)))
            val release = CompletableDeferred<Unit>()
            val session = open(rig.admitted(0), HoldsAfterEnd(release))
            val control = session.control.await()
            (control.openStream() as WebTransportStreamOpen.Opened).stream
            assertEquals(1, session.core.streams.liveCount)
            session.core.settle(peerEnd)
            runCurrent()
            assertEquals(emptyList(), unread.did.filterIsInstance<EndpointDid.Stopped>(), "kept: a read may still come for what arrived")
            session.core.streams.sweep()
            assertEquals(listOf<EndpointDid>(EndpointDid.Stopped(gone)), unread.did.filterIsInstance<EndpointDid.Stopped>())
            session.core.streams.sweep()
            assertEquals(1, unread.did.count { it is EndpointDid.Stopped }, "once")
            assertEquals(0, session.core.streams.liveCount)
            release.complete(Unit)
            rig.end()
        }

    @Test
    fun aHandlerThatThrowsResetsItsStreamWithInternalErrorAndEndsTheSessionWithWhatItThrew() =
        recordedTest {
            val rig = serverRig()
            val bug = IllegalStateException("the application failed")
            val session = open(rig.admitted(0), Handles { throw bug })
            val peer = ConnectStreamPeer().apply { send(bidiHeader(0)) }
            rig.arrive(peerStream(4, peer))
            runCurrent()

            val internal = Http3ErrorCode.INTERNAL_ERROR
            assertEquals(listOf(EndpointDid.Reset(internal), EndpointDid.Stopped(internal)), peer.did.take(2), "never code 0")
            val ended = assertIs<SessionState.Ended>(session.core.state(), "the app's bug ends the session")
            val aborted = assertIs<WebTransportSessionEnd.AbortedByLocal>(ended.end)
            assertSame(bug, assertIs<WebTransportAbort.HandlerFailed>(aborted.why).thrown)
            rig.end()
        }

    @Test
    fun applicationCodesGoOutMappedIntoWebTransportsSlice() =
        recordedTest {
            val rig = serverRig()
            val session =
                open(
                    rig.admitted(0),
                    Handles {
                        val sendReceivePair = it as WebTransportStream
                        val send = sendReceivePair.send
                        val receive = sendReceivePair.receive
                        send.reset(WebTransportAppErrorCode(0x1e7u))
                        receive.stop(WebTransportAppErrorCode(0x1e7u))
                    },
                )
            val peer = ConnectStreamPeer().apply { send(bidiHeader(0)) }
            rig.arrive(peerStream(4, peer))
            runCurrent()

            assertEquals(listOf(EndpointDid.Reset(code0x1e7), EndpointDid.Stopped(code0x1e7)), peer.did.take(2))
            session.connect.fin()
            rig.end()
        }

    @Test
    fun thePeersCodesComeInAsWebTransportStreamCodes() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val session = open(core)
            session.control.await()
            val reset = ScopedRead.End.PeerReset(QuicAppErrorCode(code0x1e7))
            val receive = receiveOf(core, OneAnswer(reset))
            assertEquals(
                WebTransportRead.End.PeerReset(WebTransportStreamCode.Application(WebTransportAppErrorCode(0x1e7u))),
                receive.read { this }.fold({ it }, { it }),
            )
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = Gone.PeerStopped(QuicAppErrorCode(gone)) }
            val adopted = (core.streams.adopt(RawStream.SendOnly(send)) as StreamAdoption.Adopted).stream
            assertEquals(
                WebTransportGone.PeerStopped(WebTransportStreamCode.SessionGone),
                WebTransportSendStream(send, adopted, HeaderDue.Clear).write(buffer(1)),
            )
            session.connect.fin()
        }

    @Test
    fun aWriteAfterThisSideFinishedAnswersFinishedAndTheSessionLivesOn() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val session = open(core)
            session.control.await()
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = Gone.Finished }
            val adopted = (core.streams.adopt(RawStream.SendOnly(send)) as StreamAdoption.Adopted).stream

            assertEquals(WebTransportGone.Finished, WebTransportSendStream(send, adopted, HeaderDue.Clear).write(buffer(1)))
            assertIs<SessionState.Open>(core.state())
            session.connect.fin()
        }

    @Test
    fun aWriteRefusedForAnotherCallsWriteAnswersSenderBusyAndLeavesTheDirectionOpen() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val session = open(core)
            session.control.await()
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = NotNow.SenderBusy }
            val adopted = (core.streams.adopt(RawStream.SendOnly(send)) as StreamAdoption.Adopted).stream
            val stream = WebTransportSendStream(send, adopted, HeaderDue.Clear)

            assertEquals(WebTransportNotNow.SenderBusy, stream.write(buffer(1)))
            assertEquals(1, core.streams.liveCount, "the refusal ended nothing: the session still tracks the stream")
            send.refuseWith = null
            assertEquals(WebTransportWrite.Written, stream.write(buffer(2), SendEnd.Finish))
            assertEquals(0, core.streams.liveCount, "the finishing write took the stream's one direction out")
            session.connect.fin()
        }

    @Test
    fun handleStreamsAnswersOnceTheSessionEndedAndEveryHandlerReturned() =
        recordedTest {
            val rig = serverRig()
            val release = CompletableDeferred<Unit>()
            val session = open(rig.admitted(0), Handles { release.await() })
            val control = session.control.await()
            rig.arrive(peerStream(4, ConnectStreamPeer().apply { send(bidiHeader(0)) }))
            runCurrent()
            assertEquals(WebTransportStreamsHandled.AlreadyHandled, control.handleStreams { })

            session.connect.fin()
            runCurrent()
            assertEquals(false, session.end.isCompleted, "a handler still runs: the block waits for it")
            release.complete(Unit)
            assertIs<WebTransportSessionEnd.ByPeer>(session.end.await())
            rig.end()
        }

    private fun buffer(vararg bytes: Int): ReadBuffer {
        val buffer = FixtureBuffers.allocate(bytes.size.bytes)
        for (b in bytes) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        return buffer
    }

    /** An Int as two big-endian bytes, its size stated. */
    private object TwoBytes : Encoder<Int> {
        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeByte((value shr 8).toByte())
            buffer.writeByte(value.toByte())
        }

        override fun wireSize(
            value: Int,
            context: EncodeContext,
        ): WireSize = WireSize.exact(2.bytes)
    }

    /** An encoder that fails as it writes. */
    private object Throwing : Encoder<Int> {
        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ): Unit = throw IllegalStateException("the application's encoder failed")
    }

    /** A frame of a one-byte length, then that many bytes, decoded as their values. */
    private object LengthPrefixed : Codec<List<Int>>, FrameDetector {
        override val wireSize: WireSize = WireSize.atLeast(ByteCount.ZERO)

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): List<Int> {
            val length = buffer.readByte().toInt()
            return List(length) { buffer.readByte().toInt() and 0xFF }
        }

        override fun encode(
            buffer: WriteBuffer,
            value: List<Int>,
            context: EncodeContext,
        ) = throw UnsupportedOperationException("receives only")

        override fun frameSize(
            stream: StreamProcessor,
            baseOffset: Int,
        ): FrameSize =
            if (stream.available() < baseOffset + 1) {
                FrameSize.NeedsMoreData
            } else {
                FrameSize.declared(0, (1 + (stream.peekByte(baseOffset).toInt() and 0xFF)).toLong())
            }
    }

    private fun receiveOf(
        core: WebTransportSessionCore,
        receive: SeamReceiveStream,
    ): WebTransportReceiveStream {
        val adopted = (core.streams.adopt(RawStream.ReceiveOnly(receive)) as StreamAdoption.Adopted).stream
        return WebTransportReceiveStream(receive, adopted)
    }

    /** A receiving direction whose every read answers [answer]. */
    private class OneAnswer(
        private val answer: ScopedRead.NoData,
    ) : SeamReceiveStream() {
        override val id = QuicStreamId(3)
        override val readPolicy: Deadline = Deadline.Within(1.seconds)
        override val origin: QuicStreamOrigin = QuicStreamOrigin.Confirmed

        override fun markReplaySafe() = Unit

        override suspend fun readNext(policy: Deadline): Any = answer

        override fun readDone(bytes: ReadBuffer) = Unit

        override suspend fun readNextKeeping(
            policy: Deadline,
            atLeast: ReadAtLeast,
        ): Any = answer

        override fun readKept(bytes: ReadBuffer) = Unit

        override suspend fun <T> receiveNext(
            decoder: Decoder<T>,
            framing: FrameDetector,
            maxFrameBytes: ByteCount,
            policy: Deadline,
        ): NextFrame<T> = throw UnsupportedOperationException()

        override fun receiveDone() = Unit

        override fun stop(code: QuicAppErrorCode) = Unit

        override fun receive(receiver: QuicStreamReceiver): StreamReceive = StreamReceive.NotReceiving.AlreadyReading
    }
}
