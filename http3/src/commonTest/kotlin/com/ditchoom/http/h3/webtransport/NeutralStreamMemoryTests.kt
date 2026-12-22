@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeDatagrams
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.TrackingBuffers
import com.ditchoom.http.h3.carried
import com.ditchoom.http.h3.peerStream
import com.ditchoom.io.Arrival
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportAppErrorCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import com.ditchoom.webtransport.WebTransportStream as NeutralStreamView

/** What a stream's writes keep for reuse goes back to the connection's memory with the stream's sending direction, however that ends. */
class NeutralStreamMemoryTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private object Number : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(4.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    /** How a test writes on a stream: a value with its codec, or into a lent buffer. */
    private enum class Write { Value, Block }

    private fun ConnectStreamPeer.sent(): List<Int> = did.filterIsInstance<EndpointDid.Wrote>().flatMap { it.bytes }

    private suspend fun NeutralStreamView.write(how: Write) {
        when (how) {
            Write.Value -> send.write(7, Number)
            Write.Block -> send.write { writeInt(7) }
        }.fold({ }, { })
    }

    /** One session over a fake connection whose memory is [memory], with one stream to open. */
    private inner class Rig(
        val scope: TestScope,
    ) {
        val memory = TrackingBuffers()
        val peer = ConnectStreamPeer()
        val mine = FakeStream(4, peer)
        val link =
            QuicLink(
                FakeQuicConnection(bidi = ArrayDeque(listOf(mine)), bufferFactory = memory, datagrams = FakeDatagrams()),
                TransportConfig.Default,
            )
        val table = WebTransportSessions(WebTransportSessionLimit(8u), link)
        val core = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
        val session: OpenSession = scope.open(core, HoldsAfterEnd(CompletableDeferred(Unit)))

        suspend fun neutral(): NeutralWebTransportSession {
            val control = session.control.await()
            val facts = WebTransportFacts(WebTransportSessionId(core.id), WebTransportVersion.entries.first(), WebTransportSubprotocol.None)
            val datagrams = WebTransportDatagramDemux(link, FixtureBuffers).registerQueued(core, link.carried())
            return NeutralWebTransportSession(WebTransportSession(control, facts, datagrams))
        }

        suspend fun opened(): NeutralStreamView = assertIs<StreamOpen.Opened<NeutralStreamView>>(neutral().open()).stream

        fun assertAllBack(what: String) {
            scope.runCurrent()
            assertTrue(memory.allocations > 0, "$what: the stream took no memory, so the test measures nothing")
            assertEquals(0, memory.live.size, "$what: buffers kept")
            assertEquals(0, memory.freedTwice, "$what: given back twice")
        }
    }

    private fun ended(
        what: String,
        end: suspend Rig.(NeutralStreamView) -> Unit,
    ) = recordedTest {
        for (how in Write.entries) {
            val rig = Rig(this)
            val stream = rig.opened()
            stream.write(how)
            runCurrent()
            rig.end(stream)
            rig.assertAllBack("$what, $how")
            rig.session.connect.fin()
            runCurrent()
        }
    }

    @Test
    fun aFinishedStreamKeepsNothing() = ended("finished") { it.send.closeWrite().fold({ }, { why -> error("$why") }) }

    @Test
    fun aResetStreamKeepsNothing() = ended("reset") { it.send.reset(WebTransportAppErrorCode(3u)) }

    @Test
    fun aStreamThePeerStoppedKeepsNothing() =
        ended("stopped") {
            mine.send.refuseWith = Gone.PeerStopped(QuicAppErrorCode(WebTransportWire.toHttp3ErrorCode(3)))
            it.write(Write.Block)
        }

    @Test
    fun aStreamWhoseSessionEndedKeepsNothing() = ended("session ended") { session.connect.fin() }

    @Test
    fun aWriteAfterTheStreamEndedKeepsNothing() =
        recordedTest {
            for (how in Write.entries) {
                val rig = Rig(this)
                val stream = rig.opened()
                stream.send.reset(WebTransportAppErrorCode(3u))
                stream.write(how)
                rig.assertAllBack("written after its reset, $how")
                rig.session.connect.fin()
                runCurrent()
            }
        }

    @Test
    fun aFinishAfterAResetThatDroppedAnUnsentValueAnswersTheReset() =
        recordedTest {
            val rig = Rig(this)
            val stream = rig.opened()
            stream.write(Write.Value)
            assertEquals(emptyList(), rig.peer.did, "the value has not left yet")
            stream.send.reset(WebTransportAppErrorCode(3u))
            assertIs<End.WeReset>(stream.send.closeWrite().fold({ null }, { it }))
            rig.assertAllBack("reset with a value unsent")
            rig.session.connect.fin()
        }

    /** The ordinary end: every value written before the finish reaches the peer, in order, and then our FIN. */
    @Test
    fun allThatWasWrittenBeforeTheFinishIsSentThenTheFin() =
        recordedTest {
            val rig = Rig(this)
            val stream = rig.opened()
            for (value in 1..3) stream.send.write(value, Number).fold({ }, { fail("$it") })
            stream.send.write { writeInt(4) }.fold({ }, { fail("$it") })
            stream.send.write(5, Number).fold({ }, { fail("$it") })
            stream.send.closeWrite().fold({ }, { fail("$it") })
            assertEquals(bidiHeader(0) + (1..5).flatMap { listOf(0, 0, 0, it) }, rig.peer.sent())
            assertEquals(1, rig.mine.send.finishes)
            stream.send.closeWrite().fold({ }, { fail("a second finish: $it") })
            assertEquals(End.WeFinished, stream.send.write { writeInt(6) }.fold({ null }, { it }))
            rig.assertAllBack("finished")
            rig.session.connect.fin()
        }

    /** Our finish ends our direction alone: the peer goes on sending, and all of it is read. */
    @Test
    fun aStreamWeFinishedStillReadsWhatThePeerSends() =
        recordedTest {
            val rig = Rig(this)
            val stream = rig.opened()
            stream.write(Write.Value)
            stream.send.closeWrite().fold({ }, { fail("$it") })
            for (value in 1..2) {
                rig.peer.send(listOf(0, 0, 0, value))
                assertEquals(value, stream.receive.read(atLeast = 4) { readInt() }.fold({ it }, { fail("$it") }))
            }
            rig.peer.fin()
            assertEquals(End.PeerFinished, stream.receive.read { skip() }.fold({ null }, { it }))
            rig.assertAllBack("finished, then read")
            rig.session.connect.fin()
        }

    /** The peer stops reading while a write waits for it: the write is answered, and its memory comes back once, not under it. */
    @Test
    fun aWriteInFlightWhenThePeerStopsReadingIsAnsweredAndGivesItsMemoryBackOnce() =
        recordedTest {
            for (how in Write.entries) {
                val rig = Rig(this)
                val stream = rig.opened()
                stream.write(Write.Block)
                rig.mine.send.writeGate = CompletableDeferred()
                val writing = async { stream.write(how).also { stream.send.scopedSends.flushed(Deadline.UntilClosed) } }
                runCurrent()
                stream.send.write(8, Number).fold({ }, { })
                rig.mine.send.refuseWith = Gone.PeerStopped(QuicAppErrorCode(WebTransportWire.toHttp3ErrorCode(3)))
                rig.mine.send.writeGate
                    ?.complete(Unit)
                writing.await()
                assertIs<End.PeerReset>(stream.send.closeWrite().fold({ null }, { it }), "$how")
                rig.assertAllBack("stopped with a write in flight, $how")
                rig.session.connect.fin()
                runCurrent()
            }
        }

    /** A reset while a write waits for the peer: the write's own buffer is given back when the write is over, not before. */
    @Test
    fun aWriteInFlightAtAResetGivesItsMemoryBackOnce() =
        recordedTest {
            for (how in Write.entries) {
                val rig = Rig(this)
                val stream = rig.opened()
                stream.write(Write.Block)
                rig.mine.send.writeGate = CompletableDeferred()
                val writing = async { stream.write(how).also { stream.send.scopedSends.flushed(Deadline.UntilClosed) } }
                runCurrent()
                stream.send.reset(WebTransportAppErrorCode(3u))
                writing.await()
                rig.assertAllBack("reset with a write in flight, $how")
                rig.session.connect.fin()
                runCurrent()
            }
        }

    /** The peer opens [raw] in [rig]'s session, whose accept loop runs [block] on it. */
    private suspend fun TestScope.accepted(
        rig: Rig,
        raw: FakeStream,
        block: suspend (NeutralStreamView) -> Unit,
    ): Job {
        val neutral = rig.neutral()
        backgroundScope.launch { neutral.acceptEach { block((it as Arrival.Confirmed).stream) } }
        // The session registers its handler on a thread of its own; a stream before that would be held, which is not what this shows.
        while (rig.core.streams.handling() !is StreamHandling.Handling) yield()
        return launch {
            rig.core.streams.runIncoming(RawStream.Both(raw.send, raw.receive), { live ->
                WebTransportStream(
                    WebTransportSendStream(raw.send, live, HeaderDue.Clear),
                    WebTransportReceiveStream(raw.receive, live),
                )
            }) { (rig.core.streams.handling() as StreamHandling.Handling).handler(it) }
        }
    }

    @Test
    fun aStreamThePeerOpenedKeepsNothingOnceItsBlockReturnedAndWhatTheBlockWroteIsSent() =
        recordedTest {
            for (how in Write.entries) {
                val rig = Rig(this)
                val theirs = ConnectStreamPeer()
                val returned = CompletableDeferred<Unit>()
                accepted(rig, peerStream(8, theirs) as FakeStream) {
                    it.write(how)
                    returned.complete(Unit)
                }
                returned.await()
                rig.assertAllBack("block returned, $how")
                assertEquals(listOf(0, 0, 0, 7), theirs.sent(), "$how")
                rig.session.connect.fin()
                runCurrent()
            }
        }

    /** The block returns while its first value waits for the peer and its second is queued behind it: both are sent before the stream ends. */
    @Test
    fun aBlockThatReturnsWithAValueQueuedBehindOneInFlightLosesNeither() =
        recordedTest {
            val rig = Rig(this)
            val theirs = ConnectStreamPeer()
            val raw = peerStream(8, theirs) as FakeStream
            val gate = CompletableDeferred<Unit>()
            raw.send.writeGate = gate
            val returned = CompletableDeferred<Unit>()
            accepted(rig, raw) {
                it.send.write(1, Number).fold({ }, { fail("$it") })
                repeat(3) { yield() }
                it.send.write(2, Number).fold({ }, { fail("$it") })
                returned.complete(Unit)
            }
            returned.await()
            runCurrent()
            assertEquals(emptyList(), theirs.sent(), "the peer takes nothing yet")
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(0, 0, 0, 1, 0, 0, 0, 2), theirs.sent())
            rig.assertAllBack("block returned with two values owed")
            rig.session.connect.fin()
        }

    /**
     * The peer takes nothing for a minute after the block returned: the stream waits, as a closeWrite does. It never ends with a value dropped,
     * which the peer would read as a whole answer.
     */
    @Test
    fun aBlockThatReturnsWithValuesOwedWaitsForASlowPeerAndLosesNone() =
        recordedTest {
            val rig = Rig(this)
            val theirs = ConnectStreamPeer()
            val raw = peerStream(8, theirs) as FakeStream
            val gate = CompletableDeferred<Unit>()
            raw.send.writeGate = gate
            val returned = CompletableDeferred<Unit>()
            val over =
                accepted(rig, raw) {
                    it.send.write(1, Number).fold({ }, { fail("$it") })
                    repeat(3) { yield() }
                    it.send.write(2, Number).fold({ }, { fail("$it") })
                    returned.complete(Unit)
                }
            returned.await()
            testScheduler.advanceTimeBy(1.minutes)
            runCurrent()
            assertTrue(over.isActive, "the stream ended with values owed")
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(0, 0, 0, 1, 0, 0, 0, 2), theirs.sent())
            assertTrue(over.isCompleted, "all was sent, so the stream is over")
            rig.assertAllBack("block returned, then a slow peer")
            rig.session.connect.fin()
        }

    /** The session ends while the stream waits for its peer: the wait ends with it, the direction is reset, and nothing is kept. */
    @Test
    fun aBlocksOwedValuesWaitNoLongerThanTheSession() =
        recordedTest {
            val rig = Rig(this)
            val theirs = ConnectStreamPeer()
            val raw = peerStream(8, theirs) as FakeStream
            raw.send.writeGate = CompletableDeferred()
            val returned = CompletableDeferred<Unit>()
            val over =
                accepted(rig, raw) {
                    it.send.write(1, Number).fold({ }, { fail("$it") })
                    repeat(3) { yield() }
                    it.send.write(2, Number).fold({ }, { fail("$it") })
                    returned.complete(Unit)
                }
            returned.await()
            runCurrent()
            rig.session.connect.fin()
            runCurrent()
            assertTrue(over.isCompleted, "the session's end ends the wait")
            assertTrue(theirs.did.any { it is EndpointDid.Reset }, "cut, so reset and never finished: ${theirs.did}")
            rig.assertAllBack("session ended with values owed")
        }

    /** A value the stream refused for a reason that does not end it: the stream is reset, never finished as if all had left. */
    @Test
    fun aBlockWhoseLastValueCannotLeaveCutsTheStream() =
        recordedTest {
            val rig = Rig(this)
            val theirs = ConnectStreamPeer()
            val raw = peerStream(8, theirs) as FakeStream
            raw.send.refuseWith = NotNow.SenderBusy
            val over = accepted(rig, raw) { it.send.write(1, Number).fold({ }, { fail("$it") }) }
            runCurrent()
            over.join()
            assertTrue(theirs.did.any { it is EndpointDid.Reset }, "${theirs.did}")
            rig.assertAllBack("a value that could not leave")
            rig.session.connect.fin()
        }
}
