package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.socket.http3.codec.WebTransportErrorCode
import com.ditchoom.socket.http3.codec.WebTransportStreamCode
import com.ditchoom.socket.http3.codec.WebTransportWire
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamOrigin
import com.ditchoom.socket.quic.QuicStreamReceiver
import com.ditchoom.socket.quic.ReadAtLeast
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.StreamReceive
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Layer 1, a session's own streams (draft-ietf-webtrans-http3-17 §4.2-§4.4, §6): what an open puts first on the wire,
 * how the application's 32-bit codes map, and that the session's end reaches every stream as `WT_SESSION_GONE`.
 */
class WebTransportSessionStreamsTests {
    private val gone = WebTransportWire.WT_SESSION_GONE
    private val code0x1e7 = WebTransportWire.toHttp3ErrorCode(0x1e7)

    @Test
    fun anOpenedBidiStreamCarriesTheSignalAndSessionIdAsItsFirstBytes() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val sessions = testSessions(FakeQuicConnection(bidi = ArrayDeque(listOf(FakeStream(8, peer)))))
            val session = open((sessions.admit(QuicStreamId(4)) as SessionAdmit.Admitted).session)
            val stream = assertIs<WebTransportStreamOpen.Opened<WebTransportStream>>(session.control.await().openStream()).stream

            assertEquals(
                listOf<EndpointDid>(EndpointDid.Wrote(bidiHeader(4), fin = false)),
                peer.did,
                "queued at the open, before any write",
            )
            assertEquals(WebTransportWrite.Written, stream.send.write(buffer(1)))
            assertEquals(EndpointDid.Wrote(listOf(1), fin = false), peer.did.last())
            session.connect.fin()
        }

    @Test
    fun anOpenedUniStreamCarriesItsTypeAndSessionIdAsItsFirstBytes() =
        recordedTest {
            val peer = ConnectStreamPeer()
            val sessions = testSessions(FakeQuicConnection(outgoing = ArrayDeque(listOf<QuicSendStream>(FakeSend(2, peer)))))
            val session = open((sessions.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session)
            assertIs<WebTransportStreamOpen.Opened<WebTransportSendStream>>(session.control.await().openSendStream())

            assertEquals(listOf<EndpointDid>(EndpointDid.Wrote(uniHeader(0), fin = false)), peer.did)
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
                assertEquals(listOf(EndpointDid.Reset(gone), EndpointDid.Stopped(gone)), peer.did.filterNot { it is EndpointDid.Wrote })
            }
            assertEquals(WebTransportWrite.SessionEnded(end), mine.send.write(buffer(1)))
            assertEquals(WebTransportRead.End.SessionEnded(end), theirs.receive.read { it }.fold({ it }, { it }))
            assertEquals(WebTransportStreamOpen.SessionEnded(end), control.openStream(), "draft-17 §6: no new stream")
            assertEquals(0, session.core.streams.liveCount)
            release.complete(Unit)
            rig.end()
        }

    @Test
    fun aHandlerThatThrowsResetsItsStreamWithApplicationCodeZeroAndTheSessionLivesOn() =
        recordedTest {
            val rig = serverRig()
            val session = open(rig.admitted(0), Handles { throw IllegalStateException("the application failed") })
            val peer = ConnectStreamPeer().apply { send(bidiHeader(0)) }
            rig.arrive(peerStream(4, peer))
            runCurrent()

            val zero = WebTransportWire.toHttp3ErrorCode(0)
            assertEquals(listOf(EndpointDid.Reset(zero), EndpointDid.Stopped(zero)), peer.did.take(2))
            assertEquals(SessionState.Open, session.core.state())
            session.connect.fin()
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
                        val (send, receive) = it as WebTransportStream
                        send.reset(WebTransportErrorCode(0x1e7u))
                        receive.stop(WebTransportErrorCode(0x1e7u))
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
                WebTransportRead.End.PeerReset(WebTransportStreamCode.Application(WebTransportErrorCode(0x1e7u))),
                receive.read { it }.fold({ it }, { it }),
            )
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = StreamWrite.NotWritten.PeerStopped(QuicAppErrorCode(gone)) }
            val adopted = (core.streams.adopt(RawStream.SendOnly(send)) as StreamAdoption.Adopted).stream
            assertEquals(
                WebTransportWrite.PeerStopped(WebTransportStreamCode.SessionGone),
                WebTransportSendStream(send, adopted).write(buffer(1)),
            )
            session.connect.fin()
        }

    @Test
    fun aWriteAfterThisSideFinishedAnswersFinishedAndTheSessionLivesOn() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val session = open(core)
            session.control.await()
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = StreamWrite.NotWritten.Finished }
            val adopted = (core.streams.adopt(RawStream.SendOnly(send)) as StreamAdoption.Adopted).stream

            assertEquals(WebTransportWrite.Finished, WebTransportSendStream(send, adopted).write(buffer(1)))
            assertIs<SessionState.Open>(core.state())
            session.connect.fin()
        }

    @Test
    fun aWriteRefusedForAnotherCallsWriteAnswersSenderBusyAndLeavesTheDirectionOpen() =
        recordedTest {
            val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val session = open(core)
            session.control.await()
            val send = FakeSend(3, ConnectStreamPeer()).apply { refuseWith = StreamWrite.NotWritten.SenderBusy }
            val adopted = (core.streams.adopt(RawStream.SendOnly(send)) as StreamAdoption.Adopted).stream
            val stream = WebTransportSendStream(send, adopted)

            assertEquals(WebTransportWrite.SenderBusy, stream.write(buffer(1)))
            assertEquals(1, core.streams.liveCount, "the refusal ended nothing: the session still tracks the stream")
            send.refuseWith = null
            assertEquals(WebTransportWrite.Written, stream.writeAndFinish(buffer(2)))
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
        val buffer = BufferFactory.Default.allocate(bytes.size)
        for (b in bytes) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        return buffer
    }

    private fun receiveOf(
        core: WebTransportSessionCore,
        receive: QuicReceiveStream,
    ): WebTransportReceiveStream {
        val adopted = (core.streams.adopt(RawStream.ReceiveOnly(receive)) as StreamAdoption.Adopted).stream
        return WebTransportReceiveStream(receive, adopted)
    }

    /** A receiving direction whose every read answers [answer]. */
    private class OneAnswer(
        private val answer: ScopedRead.NoData,
    ) : QuicReceiveStream {
        override val id = QuicStreamId(3)
        override val readPolicy: ReadPolicy = ReadPolicy.Bounded(1.seconds)
        override val origin: QuicStreamOrigin = QuicStreamOrigin.Confirmed

        override fun markReplaySafe() = Unit

        override suspend fun readNext(policy: ReadPolicy): Any = answer

        override fun readDone(bytes: ReadBuffer) = Unit

        override suspend fun readNextKeeping(
            policy: ReadPolicy,
            atLeast: ReadAtLeast,
        ): Any = answer

        override fun readKept(bytes: ReadBuffer) = Unit

        override suspend fun receiveNext(
            decoder: Decoder<*>,
            framing: FrameDetector,
            maxFrameBytes: Int,
            policy: ReadPolicy,
        ): Any? = throw UnsupportedOperationException()

        override fun receiveDone() = Unit

        override fun stop(code: QuicAppErrorCode) = Unit

        override fun receive(receiver: QuicStreamReceiver): StreamReceive = StreamReceive.NotReceiving.AlreadyReading
    }
}
