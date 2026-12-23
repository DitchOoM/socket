package com.ditchoom.quic.quiche.core.stream

import com.ditchoom.io.LocalStall
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamRecvStep
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** What a stream's user inside its connection is told and may do, with a scripted quiche and the test as the connection. */
class StreamTurnTests {
    private val stub = StubQuicheApi()
    private val api = ListsAgain(stub)
    private val q = QuicheConnRef(api, QuicheConn(1L))
    private val table =
        StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, testLoopMemory().drains, EarlyCopy.Off, SendBook())
    private val stream = QuicStreamId(0L)
    private val told = ArrayList<String>()

    /** What the sink does when it is told; a test sets it. */
    private var onReadable: () -> Unit = {}
    private var onRoom: () -> Unit = {}
    private val turn =
        table.seat(
            stream,
            object : StreamSink {
                override fun readable() {
                    told += "readable"
                    onReadable()
                }

                override fun room() {
                    told += "room"
                    onRoom()
                }

                override fun stopped(code: QuicAppErrorCode) {
                    told += "stopped ${code.value}"
                }

                override fun ended(end: ConnEnd) {
                    told += "ended"
                }
            },
        )

    /** quiche: a send to a stream with room lists it as writable again. Fails a walk that does not end. */
    private class ListsAgain(
        private val stub: StubQuicheApi,
    ) : QuicheApi by stub {
        private var listed = 0
        var reads = 0

        override fun connStreamRecvStep(
            conn: QuicheConn,
            streamId: QuicStreamId,
            buf: Long,
            bufLen: Int,
        ): StreamRecvStep {
            reads++
            return StreamRecvStep.data(0, fin = true)
        }

        override fun connStreamWritableNext(conn: QuicheConn): Long {
            check(++listed <= MOST_LISTED) { "the walk over the writable streams does not end" }
            return stub.connStreamWritableNext(conn)
        }

        override fun connStreamSendStep(
            conn: QuicheConn,
            stream: QuicStreamId,
            buf: Long,
            bufLen: Int,
            fin: Boolean,
        ): StreamSendStep {
            if (stub.connStreamSendResult == null) stub.writableStreams.addLast(stream.id)
            return stub.connStreamSendStep(conn, stream, buf, bufLen, fin)
        }
    }

    @Test
    fun theWalkOverWritableStreamsEndsForAUserWithNothingToSend() {
        stub.writableStreams.addLast(stream.id)
        table.wake()
        assertEquals(emptyList(), told)
    }

    @Test
    fun aUserThatLeftHasNothingParkedOnTheStream() {
        turn.awaits(Awaits.Reply)
        stub.connStreamSendResult = 3
        give(10)
        turn.leave()
        assertSame(Nobody, table.readerOf(stream))
        assertSame(Nobody, table.writerOf(stream))
        assertEquals(0, table.reads.waiting)
        assertEquals(Backlog.None, table.backlog())
    }

    /** quiche would keep a finished stream listed as readable after a read of no bytes that found its FIN. */
    @Test
    fun aReadWithNoRoomFindsNothingYetAndNeverReachesQuiche() {
        val answer = turn.take(1L, 0).fold({ "more $it" }, { "last $it" }, { "nothing yet" }, { "gone" }, { "reset" }, { "error $it" })
        assertEquals("nothing yet", answer)
        assertEquals(0, api.reads)
    }

    @Test
    fun aUserThatSendsNothingHearsThePeersStopWithItsCode() {
        stub.streamCapacity = QUICHE_ERR_STREAM_STOPPED.toLong()
        stub.connStreamSendResult = QUICHE_ERR_STREAM_STOPPED
        stub.connStreamSendErrorCode = QuicAppErrorCode(9L)
        stub.writableStreams.addLast(stream.id)
        table.wake()
        assertEquals(listOf("stopped 9"), told)
    }

    @Test
    fun aGiveThatLeftBytesIsToldOfRoomOnceAndAgainWhenItWaitsAgain() {
        stub.connStreamSendResult = 3
        give(10)
        onRoom = { if (told.size == 1) give(7) }
        repeat(3) {
            stub.writableStreams.addLast(stream.id)
            table.wake()
        }
        assertEquals(listOf("room", "room"), told, "the first give and the one made in the call each waited once")
    }

    @Test
    fun aUserIsToldOfBytesInEveryTurnThatFindsSome() {
        stub.readableStreams.add(stream.id)
        table.wake()
        table.wake()
        assertEquals(listOf("readable", "readable"), told)
    }

    /** The user ends the stream in the very call the table's walk makes: the entry goes once, so the next two streams get an entry each. */
    @Test
    fun aStreamItsUserEndsInsideTheWalkIsLetGoOnce() {
        turn.reset(QuicAppErrorCode(1L))
        stub.streamRecvSteps.addLast(StreamRecvStep.data(4, true))
        onReadable = { turn.take(1L, 16) }
        stub.readableStreams.add(stream.id)
        table.wake()
        assertEquals(0, table.liveStreams())
        table.entry(QuicStreamId(4L))
        table.entry(QuicStreamId(8L))
        assertEquals(listOf(4L, 8L), listOf(table.entry(QuicStreamId(4L)).id.id, table.entry(QuicStreamId(8L)).id.id))
    }

    @Test
    fun theConnectionsEndIsToldOnceAndNoGiveIsTakenAfterIt() {
        table.endAll(ConnEnd.IdleTimeout(LocalStall.Unsupported))
        assertEquals(listOf("ended"), told)
        assertEquals("over", give(5))
    }

    @Test
    fun aUserThatLeftIsToldNothing() {
        turn.leave()
        stub.readableStreams.add(stream.id)
        table.wake()
        table.endAll(ConnEnd.IdleTimeout(LocalStall.Unsupported))
        assertEquals(emptyList(), told)
    }

    private fun give(length: Int): String =
        turn.give(1L, length, WriteEnd.More, took = { "took $it" }, full = { "full" }, stopped = { "stopped" }, over = { "over" })

    private companion object {
        const val MOST_LISTED = 100
    }
}
