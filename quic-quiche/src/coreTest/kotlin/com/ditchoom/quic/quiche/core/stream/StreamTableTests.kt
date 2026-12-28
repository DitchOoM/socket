package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.io.LocalStall
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail

private val idleEnd = ConnEnd.IdleTimeout(LocalStall.Unsupported)

class StreamTableTests {
    private val api = StubQuicheApi()
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table =
        StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, testLoopMemory().drains, EarlyCopy.Off, SendBook())
    private val send = (table.state as Streams.Open).send

    private class Counting(
        private val answer: Retry,
    ) : Waiter {
        var retries = 0
        val ended = ArrayList<ConnEnd>()

        override fun retry(table: StreamTable): Retry {
            retries++
            return answer
        }

        override fun connectionEnded(end: ConnEnd) {
            ended += end
        }
    }

    @Test
    fun opensMaterialiseTheNextClientBidiStreamWithAZeroLengthSend() {
        assertEquals(Opened.Opened, table.tryOpen(StreamKind.Bidirectional, send))
        assertEquals(QuicStreamId(0L), table.lastOpened())
        assertEquals(Opened.Opened, table.tryOpen(StreamKind.Bidirectional, send))
        assertEquals(QuicStreamId(4L), table.lastOpened())
    }

    @Test
    fun anOpenAtThePeersLimitDoesNotSpendTheId() {
        api.connStreamSendResult = QUICHE_ERR_STREAM_LIMIT
        assertEquals(Opened.AtLimit, table.tryOpen(StreamKind.Bidirectional, send))
        api.connStreamSendResult = null
        table.tryOpen(StreamKind.Bidirectional, send)
        assertEquals(QuicStreamId(0L), table.lastOpened())
    }

    @Test
    fun aReadableStreamThePeerOpenedIsHandedUpOnceAndItsReaderRetried() {
        val reader = Counting(Retry.Again)
        table.entry(QuicStreamId(4L)).park(reader, Awaits.Reply)
        api.readableStreams.addAll(listOf(1L, 4L))
        table.wake()
        table.wake()
        val incoming = ArrayList<QuicStreamId>()
        table.takeIncoming { incoming += it }
        assertEquals(listOf(QuicStreamId(1L)), incoming)
        assertEquals(2, reader.retries)
    }

    /** A send queue that holds memory while nothing of it waits. */
    private class Holding : Waiter {
        var resets = 0

        override fun retry(table: StreamTable): Retry = Retry.Settled

        override fun connectionEnded(end: ConnEnd) = Unit

        override fun resetByUs() {
            resets++
        }
    }

    @Test
    fun aResetOfOursReachesTheQueueThatHoldsMemoryBeforeItsStreamGoes() {
        val id = QuicStreamId(1L)
        val queue = Holding()
        table.entry(id).holdQueue(queue)
        table.receiveEnded(id, Side.Finished)
        table.resetSend(id, QuicAppErrorCode(2L), AbortWhy.AppAsked)
        assertEquals(1, queue.resets)
        assertEquals(0, table.liveStreams(), "the stream is over, so nothing reaches its queue later")
    }

    @Test
    fun aReaderThatOnlyHoldsItsMemoryIsNotAReadWaitingOnThePeer() {
        val stream = QuicStreamId(4L)
        table.entry(stream).park(Counting(Retry.Held), Awaits.Reply)
        assertEquals(1, table.reads.waiting, "a read parked")
        api.readableStreams.add(4L)
        table.wake()
        assertEquals(0, table.reads.waiting, "answered, it holds its buffer and nobody waits")
        table.entry(stream).park(Counting(Retry.Again), Awaits.Reply)
        assertEquals(1, table.reads.waiting, "the next read parked")
        table.park(stream, Counting(Retry.Held), Awaits.Nothing) { fail("the stream has an entry") }
        assertEquals(0, table.reads.waiting, "it was cancelled")
    }

    /** Nothing would ever reach what waits on a spent stream, so who asked is told, and no entry is made. */
    @Test
    fun aSpentStreamTakesNoWaiterAndSaysSo() {
        val stream = QuicStreamId(0L)
        var gone = 0
        table.park(stream, Counting(Retry.Held), Awaits.Nothing) { gone++ }
        table.parkWriter(stream, Counting(Retry.Again)) { gone++ }
        table.holdQueue(stream, Counting(Retry.Settled)) { gone++ }
        table.readTheEnd(stream, Side.Finished)
        assertEquals(3, gone)
        assertEquals(0, table.liveStreams())
    }

    /** The peer owes nothing on a stream only it sends on: HTTP/3's control streams are read for as long as the connection lives. */
    @Test
    fun aReadOfAStreamOnlyThePeerSendsOnAwaitsNoReply() {
        val both = QuicStreamId(1L)
        val control = QuicStreamId(3L)
        table.entry(control).park(Counting(Retry.Again), Awaits.Reply)
        assertEquals(0, table.reads.waiting)
        api.readableStreams.add(3L)
        table.wake()
        assertEquals(0, table.reads.waiting, "woken and waiting for more")
        table.entry(both).park(Counting(Retry.Again), Awaits.Reply)
        assertEquals(1, table.reads.waiting)
    }

    @Test
    fun aWriterIsRetriedOnlyWhenItAskedAndItsStreamIsWritable() {
        val writer = Counting(Retry.Settled)
        table.entry(QuicStreamId(0L)).parkWriter(writer)
        api.writableStreams.addLast(0L)
        table.wake()
        assertEquals(0, writer.retries)
        table.wantWritable(QuicStreamId(0L))
        api.writableStreams.addLast(0L)
        table.wake()
        assertEquals(1, writer.retries)
        assertSame(Nobody, table.entry(QuicStreamId(0L)).writer)
    }

    @Test
    fun aStreamThePeerStoppedIsAskedItsCapacityWithNobodyWritingSoItsEntryAndQuichesStreamGo() {
        val id = QuicStreamId(1L)
        api.readableStreams.addLast(id.id)
        table.wake()
        table.takeIncoming { }
        table.receiveEnded(id, Side.Finished)
        assertEquals(1, table.liveStreams())
        api.streamCapacity = QUICHE_ERR_STREAM_STOPPED.toLong()
        api.writableStreams.addLast(id.id)
        table.wake()
        assertEquals(0, table.liveStreams(), "the peer's stop ended our side, and the spent entry went")
    }

    @Test
    fun aSpentStreamReportedReadableAgainIsDrainedNotHandedUpAsANewOne() {
        api.readableStreams.addAll(listOf(5L, 1L))
        table.wake()
        val incoming = ArrayList<QuicStreamId>()
        table.takeIncoming { incoming += it }
        assertEquals(listOf(QuicStreamId(5L), QuicStreamId(1L)), incoming, "the peer's streams, out of order, each once")
        for (id in listOf(1L, 5L)) {
            table.receiveEnded(QuicStreamId(id), Side.Stopped)
            table.sendEnded(QuicStreamId(id), Side.Reset(QuicAppErrorCode(0L)))
        }
        assertEquals(0, table.liveStreams())
        api.readableStreams.clear()
        api.readableStreams.addAll(listOf(1L, 5L, 9L))
        api.streamRecvStep = StreamRecvStep.reset(QuicAppErrorCode(7L))
        table.wake()
        incoming.clear()
        table.takeIncoming { incoming += it }
        assertEquals(listOf(QuicStreamId(9L)), incoming, "only the stream never seen is new")
    }

    @Test
    fun theEndFailsEveryWaiterAndWaitingOpenAndStaysRecorded() {
        val reader = Counting(Retry.Again)
        val open = Counting(Retry.Again)
        table.entry(QuicStreamId(0L)).park(reader, Awaits.Reply)
        table.opens.lane(StreamKind.Bidirectional).wait(open)
        table.endAll(idleEnd)
        assertEquals(listOf<ConnEnd>(idleEnd), reader.ended)
        assertEquals(listOf<ConnEnd>(idleEnd), open.ended)
        assertIs<ConnEnd.IdleTimeout>(assertIs<Streams.Ended>(table.state).end)
    }

    @Test
    fun theTwoLowBitsOfAnIdAreItsShapeForEachRole() {
        val client = (0L..7L).map { shapeOf(QuicStreamId(it), QuicRole.Client) }
        val server = (0L..7L).map { shapeOf(QuicStreamId(it), QuicRole.Server) }
        val c = listOf(StreamShape.LocalBidirectional, StreamShape.PeerBidirectional, StreamShape.SendOnly, StreamShape.ReceiveOnly)
        val s = listOf(StreamShape.PeerBidirectional, StreamShape.LocalBidirectional, StreamShape.ReceiveOnly, StreamShape.SendOnly)
        assertEquals(c + c, client)
        assertEquals(s + s, server)
        assertEquals(listOf(0L, 2L), listOf(StreamKind.Bidirectional, StreamKind.Unidirectional).map { it.firstLocal(QuicRole.Client) })
        assertEquals(listOf(1L, 3L), listOf(StreamKind.Bidirectional, StreamKind.Unidirectional).map { it.firstLocal(QuicRole.Server) })
        for (id in 0L..7L) assertEquals(shapeOf(QuicStreamId(id), QuicRole.Client).kind(), kindOf(QuicStreamId(id)))
    }

    @Test
    fun unidirectionalOpensTakeTheirOwnIdsAndAreLimitedApartFromBidirectionalOnes() {
        assertEquals(Opened.Opened, table.tryOpen(StreamKind.Unidirectional, send))
        assertEquals(QuicStreamId(2L), table.lastOpened())
        assertEquals(Opened.Opened, table.tryOpen(StreamKind.Bidirectional, send))
        assertEquals(QuicStreamId(0L), table.lastOpened())
        assertEquals(Opened.Opened, table.tryOpen(StreamKind.Unidirectional, send))
        assertEquals(QuicStreamId(6L), table.lastOpened())
        api.connStreamSendResult = QUICHE_ERR_STREAM_LIMIT
        assertEquals(Opened.AtLimit, table.tryOpen(StreamKind.Unidirectional, send))
        api.connStreamSendResult = null
        assertEquals(Opened.Opened, table.tryOpen(StreamKind.Unidirectional, send))
        assertEquals(QuicStreamId(10L), table.lastOpened(), "the open at the limit spent no id")
    }

    @Test
    fun aWaitingOpenOfOneKindIsRetriedOnlyByCreditOfThatKind() {
        val uni = Counting(Retry.Settled)
        val bidi = Counting(Retry.Settled)
        api.peerStreamsLeftUni = 0L
        api.peerStreamsLeftBidi = 0L
        table.opens.lane(StreamKind.Unidirectional).wait(uni)
        table.opens.lane(StreamKind.Bidirectional).wait(bidi)
        table.wake()
        assertEquals(0, uni.retries + bidi.retries)
        api.peerStreamsLeftUni = 1L
        table.wake()
        assertEquals(1, uni.retries, "MAX_STREAMS for unidirectional streams retries the waiting uni open")
        assertEquals(0, bidi.retries, "and leaves the bidirectional one waiting")
        assertEquals(1, table.opensWaiting())
    }

    @Test
    fun aSendOnlyStreamIsSpentOnceOurSideEndsAndAReceiveOnlyOneOnceThePeersDoes() {
        table.tryOpen(StreamKind.Unidirectional, send)
        val ours = table.lastOpened()
        assertSame(Side.NotPart, table.entry(ours).received)
        table.sendEnded(ours, Side.Finished)
        assertEquals(0, table.liveStreams(), "our FIN alone spends a stream we only send on")
        assertEquals(true, table.isSpent(ours))

        api.readableStreams.addLast(3L)
        table.wake()
        val incoming = ArrayList<QuicStreamId>()
        table.takeIncoming { incoming += it }
        assertEquals(listOf(QuicStreamId(3L)), incoming, "the peer's unidirectional stream is handed up")
        assertSame(Side.NotPart, table.entry(QuicStreamId(3L)).sent)
        table.receiveEnded(QuicStreamId(3L), Side.Finished)
        assertEquals(0, table.liveStreams(), "the peer's FIN alone spends a stream we only receive on")
    }
}
