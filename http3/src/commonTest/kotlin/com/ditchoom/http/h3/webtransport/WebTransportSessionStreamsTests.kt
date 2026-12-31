@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.WireSize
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
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.NotEncoded
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.WaitEnd
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportStreamCode
import com.ditchoom.webtransport.end
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
    private val peerEnd = PeerClosedClean

    private fun core(sessions: WebTransportSessions = testSessions()): WebTransportSessionCore =
        (sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session

    private fun TestScope.onVirtualTime() =
        testSessions(
            config =
                TransportConfig.Default
                    .leaked()
                    .withClocks(testScheduler.virtualClocks())
                    .withWorkers(StandardTestDispatcher(testScheduler)),
        )

    /** A session that opened one unidirectional stream over [quic]. */
    private suspend fun TestScope.uniOver(quic: QuicSendStream): Pair<OpenSession, SessionSendStream> {
        val sessions = testSessions(FakeQuicConnection(outgoing = ArrayDeque(listOf(quic))))
        val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
        return session to session.control.await().openedUni()
    }

    private suspend fun WebTransportSendStream.takes(vararg bytes: Int) = write(buffer(*bytes)).fold({ }, { fail("not sent: $it") })

    private suspend fun WebTransportReceiveStream.bytes(): List<Int> =
        read {
            List(remaining) { readByte().toInt() }
        }.fold({ it }, { fail("no bytes: $it") })

    @Test
    fun anOpenedBidiStreamSendsItsSignalAndSessionIdInFrontOfItsFirstValueInOneSend() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val sessions = testSessions(FakeQuicConnection(bidi = ArrayDeque(listOf(FakeStream(8, peer)))))
            val session = open((sessions.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session)
            val stream = session.control.await().openedBidi()

            assertEquals(emptyList(), peer.did, "nothing goes at the open")
            stream.send.takes(1)
            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(bidiHeader(4) + 1, fin = false)), peer.did, "header and value in one send")
            stream.send.takes(2)
            assertEquals(EndpointDid.Wrote(listOf(2), fin = false), peer.did.last(), "the header goes once")
            session.connect.fin()
        }

    @Test
    fun anOpenedUniStreamSendsItsTypeAndSessionIdInFrontOfItsFirstEncodedValue() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val (session, send) = uniOver(ValueSend(2, peer))

            assertEquals(emptyList(), peer.did, "nothing goes at the open")
            send.write(0x0102, TwoBytes).fold({ }, { fail("not sent: $it") })
            send.closeWrite().fold({ }, { fail("not finished: $it") })
            assertEquals(listOf(EndpointDid.Wrote(uniHeader(0) + listOf(1, 2), fin = false), EndpointDid.Finished), peer.did)
            assertEquals(0, session.core.streams.liveCount, "the finish took the stream's one direction out")
            session.connect.fin()
        }

    @Test
    fun finishingAStreamThatSentNothingSendsItsHeaderWithTheFin() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val (session, send) = uniOver(ValueSend(2, peer))

            send.closeWrite().fold({ }, { fail("not finished: $it") })
            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0), fin = true)), peer.did)
            assertEquals(0, session.core.streams.liveCount)
            session.connect.fin()
        }

    @Test
    fun aFirstWriteLargerThanOneValueSendsTheHeaderWithItsFirstPieceAndTheRestAsPlainBytes() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val (session, send) = uniOver(ValueSend(2, peer).apply { valueMaxBytes = 4 })
            val bytes = buffer(1, 2, 3, 4, 5)

            send.write(bytes).fold({ }, { fail("not sent: $it") })
            val header = uniHeader(0)
            val piece = 4 - header.size
            assertEquals(
                listOf<EndpointDid>(
                    EndpointDid.Wrote(header + listOf(1, 2, 3, 4, 5).take(piece), fin = false),
                    EndpointDid.Wrote(listOf(1, 2, 3, 4, 5).drop(piece), fin = false),
                ),
                peer.did,
            )
            assertEquals(0, bytes.remaining(), "a send takes the caller's bytes")
            assertEquals(5, bytes.limit())
            session.connect.fin()
        }

    @Test
    fun aSecondWriterWaitsForTheFirstWhichCarriesTheHeader() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val quic = FakeSend(2, peer).apply { writeGate = CompletableDeferred() }.also { it.gateAfterValues = 0 }
            val (session, send) = uniOver(quic)
            val first = async { send.takes(1) }
            quic.gateReached.await()
            val second = async { send.takes(2) }
            runCurrent()
            assertEquals(emptyList(), peer.did, "the first write waits with the header, and the second behind it")
            quic.writeGate?.complete(Unit)
            first.await()
            second.await()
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
            val quic = FakeSend(2, peer)
            val (session, send) = uniOver(quic)

            quic.refuseWith = NotNow.SenderBusy
            assertIs<Busy>(send.write(buffer(1)).failure())
            assertEquals(emptyList(), peer.did)
            assertEquals(1, session.core.streams.liveCount, "a refusal that is not an end ended nothing")
            quic.refuseWith = null
            send.takes(7)
            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0) + 7, fin = false)), peer.did)
            session.connect.fin()
        }

    @Test
    fun anEncoderThatThrowsOnTheFirstSendLeavesTheHeaderOwed() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val (session, send) = uniOver(ValueSend(2, peer))

            assertIs<NotEncoded>(send.write(0, Throwing).failure())
            send.takes(7)
            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0) + 7, fin = false)), peer.did)
            session.connect.fin()
        }

    @Test
    fun theSessionsEndResetsAndStopsEveryStreamWithSessionGoneAndTheirCallsAnswerIt() =
        recordedTest {
            val opened = ConnectStreamPeer()
            val rig = serverRig(bidi = listOf(FakeStream(1, opened)))
            val handed = CompletableDeferred<SessionStream>()
            val release = CompletableDeferred<Unit>()
            val session =
                open(
                    rig.admitted(0),
                    Handles {
                        handed.complete(it)
                        release.await()
                    },
                )
            val mine = session.control.await().openedBidi()
            val incoming = ConnectStreamPeer().apply { send(bidiHeader(0)) }
            rig.arrive(peerStream(4, incoming))
            val theirs = handed.await()
            assertEquals(2, session.core.streams.liveCount)

            session.connect.fin()
            runCurrent()
            assertTells(SessionState.Ended(peerEnd), session.core.state())
            for (peer in listOf(opened, incoming)) {
                assertEquals(
                    listOf<EndpointDid>(EndpointDid.Reset(gone)),
                    peer.did.filterNot { it is EndpointDid.Wrote },
                    "no read is out: what QUIC holds stays readable",
                )
            }
            assertTells(peerEnd.end, mine.send.write(buffer(1)).failure())
            assertTells(peerEnd.end, theirs.receive.read { skip() }.failure())
            assertTells(peerEnd.end, mine.receive.read { skip() }.failure())
            for (peer in listOf(opened, incoming)) {
                assertEquals(
                    listOf(EndpointDid.Reset(gone), EndpointDid.Stopped(gone)),
                    peer.did.filterNot { it is EndpointDid.Wrote },
                    "a read that finds nothing held stops the stream",
                )
            }
            val refused =
                assertIs<StreamNotOpened.ConnectionEnded>(
                    session.core.streams
                        .openBidi(Deadline.UntilClosed)
                        .failure(),
                    "draft-17 §6: no new stream",
                )
            assertTells(peerEnd.end, refused.end)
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
            val release = CompletableDeferred<Unit>()
            val session = open(rig.admitted(0), HoldsAfterEnd(release))
            val done = session.control.await().openedBidi()
            val open = session.core.openedBidi()
            // The answer to a finish is the promise: QUIC took the bytes and the FIN, and delivers them.
            done.send.takes(7)
            done.send.closeWrite().fold({ }, { fail("not finished: $it") })
            open.send.takes(8)

            // The close arrives before the peer has read what was promised.
            session.connect.fin()
            runCurrent()
            assertEquals(
                listOf(EndpointDid.Wrote(bidiHeader(0) + 7, fin = false), EndpointDid.Finished),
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
            val handed = CompletableDeferred<SessionStream>()
            val release = CompletableDeferred<Unit>()
            val session =
                open(
                    rig.admitted(0),
                    Handles {
                        handed.complete(it)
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
            assertTells(SessionState.Ended(peerEnd), session.core.state())

            assertEquals(listOf(7), theirs.receive.bytes(), "what arrived is readable after the session's end")
            assertSame(End.PeerFinished, theirs.receive.read { skip() }.failure())
            release.complete(Unit)
            rig.end()
        }

    /** A peer that opens a stream, writes, finishes and closes the session at once: whoever takes the stream after the end still reads all of it. */
    @Test
    fun aStreamThatNobodyHadTakenWhenTheSessionEndedIsStillTakenAndRead() =
        recordedTest {
            val rig = serverRig()
            val release = CompletableDeferred<Unit>()
            val session = open(rig.admitted(0), HoldsAfterEnd(release))
            session.control.await()
            val incoming = ConnectStreamPeer().apply { send(bidiHeader(0) + 7) }
            rig.arrive(peerStream(4, incoming))
            runCurrent()
            incoming.fin()
            session.connect.fin()
            runCurrent()
            assertTells(SessionState.Ended(peerEnd), session.core.state())
            assertEquals(false, session.core.streams.allRead.isCompleted, "something is left to read")

            val got = ArrayList<Any>()
            val end =
                session.core.streams.acceptEach { stream ->
                    got.add(stream.receive.bytes())
                    got.add(stream.receive.read { skip() }.failure())
                }
            assertEquals(listOf<Any>(listOf(7), End.PeerFinished), got)
            assertTells(peerEnd.end, end)
            assertEquals(true, session.core.streams.allRead.isCompleted, "all was read")
            release.complete(Unit)
            rig.end()
        }

    @Test
    fun aStreamTheSessionsEndCutAnswersTheBytesThatArrivedAndThenTheSessionsEnd() =
        recordedTest {
            val rig = serverRig()
            val handed = CompletableDeferred<SessionStream>()
            val release = CompletableDeferred<Unit>()
            val session =
                open(
                    rig.admitted(0),
                    Handles {
                        handed.complete(it)
                        release.await()
                    },
                )
            val incoming = ConnectStreamPeer().apply { send(bidiHeader(0)) }
            rig.arrive(peerStream(4, incoming))
            val theirs = handed.await()
            incoming.send(listOf(7))
            session.connect.fin()
            runCurrent()

            assertEquals(listOf(7), theirs.receive.bytes())
            assertTells(peerEnd.end, theirs.receive.read { skip() }.failure())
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
        atLeast: Int,
    ): Triple<Any, Any, ConnectStreamPeer> {
        val rig = serverRig()
        val release = CompletableDeferred<Unit>()
        // The session's block is still running: the app is not done with the session.
        val session = open(rig.admitted(0), HoldsAfterEnd(release))
        val core = session.core
        session.control.await()
        val peer = ConnectStreamPeer()
        val receive = receiveOf(core, FakeReceive(3, peer))

        suspend fun read(): Any = receive.read(atLeast = atLeast) { List(remaining) { readByte().toInt() } }.fold({ it }, { it })
        peer.holdUntilTurn()
        val first = async { read() }
        runCurrent()
        assertEquals(1, peer.reads, "the read is parked")
        // One pass of the loop: the bytes, the FIN and the close are in QUIC; the session's end is processed first.
        peer.send(listOf(1, 7))
        if (fin) peer.fin()
        core.settle(peerEnd)
        runCurrent()
        val answered = first.await()
        val second = async { read() }
        runCurrent()
        val next = second.await()
        release.complete(Unit)
        rig.end()
        return Triple(answered, next, peer)
    }

    @Test
    fun aParkedReadStillAnswersTheBytesAndFinQuicHeldWhenTheSessionsEndCameFirst() =
        recordedTest {
            for (atLeast in listOf(1, 2)) {
                val (first, second, peer) = endSeenBeforeTheParkedReaderWoke(fin = true, atLeast)
                assertEquals<Any>(listOf(1, 7), first)
                assertSame<Any>(End.PeerFinished, second)
                assertEquals(0, peer.did.count { it is EndpointDid.Stopped }, "nothing was stopped: the stream was not empty")
            }
        }

    @Test
    fun aParkedReadStillAnswersTheBytesQuicHeldAndThenTheSessionsEndWhenThereIsNoFin() =
        recordedTest {
            val (first, second, peer) = endSeenBeforeTheParkedReaderWoke(fin = false, atLeast = 1)
            assertEquals<Any>(listOf(1, 7), first)
            assertTells(peerEnd.end, second)
            assertEquals(1, peer.did.count { it is EndpointDid.Stopped }, "stopped once, after it was found empty")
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
            val parked = async { receive.read { skip() }.failure() }
            runCurrent()
            core.settle(peerEnd)
            runCurrent()
            assertTells(peerEnd.end, parked.await())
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
            session.control.await().openedBidi()
            assertEquals(1, session.core.streams.liveCount)
            session.core.settle(peerEnd)
            runCurrent()
            assertEquals(emptyList(), unread.did.filterIsInstance<EndpointDid.Stopped>(), "kept: a read may still come for what arrived")
            assertEquals(false, session.core.streams.allRead.isCompleted)
            session.core.streams.sweep()
            assertEquals(listOf<EndpointDid>(EndpointDid.Stopped(gone)), unread.did.filterIsInstance<EndpointDid.Stopped>())
            assertEquals(true, session.core.streams.allRead.isCompleted, "nothing is left to read")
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
            assertEquals(bug.message, assertIs<End.Threw>(ended.end).cause.message)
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
                        it.send.reset(WebTransportAppErrorCode(0x1e7u))
                        it.receive.stop(WebTransportAppErrorCode(0x1e7u))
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
            val session = open(core())
            session.control.await()
            val receive = receiveOf(session.core, OneAnswer(ScopedRead.End.PeerReset(QuicAppErrorCode(code0x1e7))))
            assertTells(
                End.PeerReset(WebTransportStreamCode.Application(WebTransportAppErrorCode(0x1e7u)).end),
                receive.read { skip() }.failure(),
            )
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = Gone.PeerStopped(QuicAppErrorCode(gone)) }
            assertTells(End.PeerReset(WebTransportStreamCode.SessionGone.end), sendOf(session.core, send).write(buffer(1)).failure())
            assertEquals(0, session.core.streams.liveCount, "an over direction leaves the session")
            session.connect.fin()
        }

    /** A session's end stops its streams, and the stop may be here before the end is: a write and a finish it met wait for that end, as a read does. */
    @Test
    fun aSendStoppedWithItsSessionAnswersTheSessionsEndOnceItIsHere() =
        recordedTest {
            val session = open(core(onVirtualTime()))
            session.control.await()
            val stopped = Gone.PeerStopped(QuicAppErrorCode(gone))
            val written = sendOf(session.core, FakeSend(3, ConnectStreamPeer()).apply { refuseWith = stopped })
            val finished = sendOf(session.core, FakeSend(7, ConnectStreamPeer()).apply { finishRefusal = stopped })
            finished.takes(1)
            val write = async { written.write(buffer(1)).failure() }
            val finish = async { finished.closeWrite().failure() }
            runCurrent()
            session.connect.fin()
            assertTells(peerEnd.end, write.await())
            assertTells(peerEnd.end, finish.await())
            assertTells(peerEnd.end, written.write(buffer(1)).failure())
        }

    /** The session's end never comes: the wait is the write's own, and what is known is answered. */
    @Test
    fun aWriteStoppedWithItsSessionWaitsForTheEndNoLongerThanItsDeadline() =
        recordedTest {
            val session = open(core(onVirtualTime()))
            session.control.await()
            val send =
                sendOf(session.core, FakeSend(3, ConnectStreamPeer()).apply { refuseWith = Gone.PeerStopped(QuicAppErrorCode(gone)) })
            val began = testScheduler.currentTime
            val end = send.write(buffer(1), Deadline.Within(5.seconds)).failure()
            assertTells(End.PeerReset(WebTransportStreamCode.SessionGone.end), end)
            assertEquals(5_000, testScheduler.currentTime - began)
            session.connect.fin()
        }

    @Test
    fun aWriteAfterThisSideFinishedAnswersFinishedAndTheSessionLivesOn() =
        recordedTest {
            val session = open(core())
            session.control.await()
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = Gone.Finished }

            assertSame(End.WeFinished, sendOf(session.core, send).write(buffer(1)).failure())
            assertSame(SessionState.Open, session.core.state())
            session.connect.fin()
        }

    @Test
    fun aWriteRefusedForAnotherCallsWriteAnswersSenderBusyAndLeavesTheDirectionOpen() =
        recordedTest {
            val session = open(core())
            session.control.await()
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = NotNow.SenderBusy }
            val stream = sendOf(session.core, send)

            assertEquals(BusyKind.Sender, assertIs<Busy>(stream.write(buffer(1)).failure()).what)
            assertEquals(1, session.core.streams.liveCount, "the refusal ended nothing: the session still tracks the stream")
            send.refuseWith = null
            stream.takes(2)
            stream.closeWrite().fold({ }, { fail("not finished: $it") })
            assertEquals(0, session.core.streams.liveCount, "the finish took the stream's one direction out")
            session.connect.fin()
        }

    @Test
    fun acceptEachAnswersOnceTheSessionEndedAndEveryBlockReturned() =
        recordedTest {
            val rig = serverRig()
            val release = CompletableDeferred<Unit>()
            val session = open(rig.admitted(0), Handles { release.await() })
            session.control.await()
            rig.arrive(peerStream(4, ConnectStreamPeer().apply { send(bidiHeader(0)) }))
            runCurrent()

            session.connect.fin()
            runCurrent()
            assertEquals(false, session.end.isCompleted, "a block still runs: the session's own waits for it")
            release.complete(Unit)
            assertTells(peerEnd, session.end.await())
            rig.end()
        }

    private fun sendOf(
        core: WebTransportSessionCore,
        send: FakeSend,
    ): SessionSendStream {
        val adopted = (core.streams.adopt(RawStream.SendOnly(send)) as StreamAdoption.Adopted).stream
        return SessionSendStream(send, adopted, HeaderDue.Clear)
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

    private fun receiveOf(
        core: WebTransportSessionCore,
        receive: SeamReceiveStream,
    ): SessionReceiveStream {
        val adopted = (core.streams.adopt(RawStream.ReceiveOnly(receive)) as StreamAdoption.Adopted).stream
        return SessionReceiveStream(receive, adopted)
    }

    /** A receiving direction whose every read answers [answer]. */
    private class OneAnswer(
        private val answer: ScopedRead.NoData,
    ) : SeamReceiveStream() {
        override val id = QuicStreamId(3)
        override val readPolicy: Deadline = Deadline.Within(1.seconds)

        override suspend fun readNext(policy: Deadline): Any = answer

        override fun readDone(bytes: ReadBuffer) = Unit

        override suspend fun readNextKeeping(
            until: WaitEnd,
            atLeast: ReadAtLeast,
        ): Any = answer

        override fun readKept(bytes: ReadBuffer) = Unit

        override suspend fun <T> receiveNext(
            decoder: Decoder<T>,
            framing: FrameDetector,
            maxFrameBytes: ByteCount,
            until: WaitEnd,
        ): NextFrame<T> = throw UnsupportedOperationException()

        override fun receiveDone() = Unit

        override fun stop(code: QuicAppErrorCode) = Unit

        override fun receive(receiver: QuicStreamReceiver): StreamReceive = StreamReceive.NotReceiving.AlreadyReading
    }
}
