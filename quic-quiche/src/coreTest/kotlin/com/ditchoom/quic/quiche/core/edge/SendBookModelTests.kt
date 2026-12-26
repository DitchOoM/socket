package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.LocalStall
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.NO_STREAM_COUNT
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.UndeliveredStreams
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.CloseOutcome
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.ConnLife
import com.ditchoom.quic.quiche.core.life.DrainUntil
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.Linger
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import com.ditchoom.quic.quiche.core.stream.EarlyCopy
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_DONE
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_INVALID_STREAM_STATE
import com.ditchoom.quic.quiche.core.stream.QUICHE_ERR_STREAM_STOPPED
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamIo
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Untaken
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.testLoopMemory
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a connection's close reports, against a model that keeps the plainest account there is: for each stream, the bytes its writes were
 * told are taken, and what the peer acknowledged. The real queues, feeds, streams, life and book of a connection run on a quiche of a
 * few lines, in whatever order a seed says: writes, finishes, resets, the peer's stops, room, packets, acknowledgements, then an end.
 */
class SendBookModelTests {
    @Test
    fun everyByteAWriteTookIsAccountedForInEveryEnding() {
        for (seed in 0 until SEEDS) Run(Random(seed)).check("seed $seed")
    }

    /** A write that saw the connection open queues after the close asked whether anything is left to deliver. */
    @Test
    fun aGracefulCloseWaitsForAWriteThatFoundTheConnectionOpen() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        conn.host.between = {
            conn.closes(GRACEFUL)
            conn.flushes()
        }
        assertSame(Queued.All, stream.outbox.queue(bytes(100), 0, WriteEnd.Finish))
        assertIs<Life.Flushing>(conn.life.view(), "the write was told its bytes are taken, and none is on its way")
        conn.runHanded()
        conn.quiche.deliverAll()
        conn.flushes()
        assertSame(CloseOutcome.Drained, assertIs<Life.Handed>(conn.life.view()).outcome)
        assertEquals(100L, conn.quiche.of(stream.id).acked)
        assertTrue(conn.quiche.of(stream.id).finAcked, "the finish the same call asked for went too")
        assertEquals(emptyList(), conn.ends())
    }

    /** The loop serves the queue after the close, while a call that found the connection open is about to ask for our FIN. */
    @Test
    fun aFinishThatFoundTheConnectionOpenGoesThoughTheQueueHeardOfTheClose() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        assertSame(Queued.All, stream.outbox.queue(bytes(10), 0, WriteEnd.More))
        conn.host.copying = {
            conn.closes(GRACEFUL)
            conn.runHanded()
        }
        val managed = BufferFactory.managed().allocate(100.bytes)
        assertSame(Queued.All, stream.outbox.queue(managed, 0, WriteEnd.Finish))
        conn.runHanded()
        conn.quiche.deliverAll()
        conn.flushes()
        assertTrue(conn.quiche.of(stream.id).finAcked)
        assertEquals(emptyList(), conn.ends())
    }

    /** The flush saw the call at work, and the call then queued nothing: the loop is told, as nothing else brings it back. */
    @Test
    fun aCallThatQueuedNothingWakesTheCloseThatWaitsForIt() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        conn.quiche.window = 0
        assertSame(Queued.All, stream.outbox.queue(bytes(OUTBOX_CAPACITY), 0, WriteEnd.More))
        conn.runHanded()
        conn.host.between = { conn.closes(GRACEFUL) }
        assertNotSame<Queued>(Queued.All, stream.outbox.queue(bytes(1), 0, WriteEnd.More))
        assertTrue(conn.host.handed.isNotEmpty())
        conn.ends()
    }

    /** All a stream sent is taken, so nothing of it waits, and the peer's stop is the last thing quiche says of it. */
    @Test
    fun aStopOfAStreamWhoseQueueIsEmptyGivesTheQueuesMemoryBack() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        assertSame(Queued.All, stream.outbox.queue(bytes(100), 0, WriteEnd.More))
        conn.runHanded()
        conn.quiche.stoppedByPeer(stream.id)
        conn.table.wake()
        assertEquals(0, conn.host.memory.live())
        assertIs<Queued.Ended>(stream.outbox.queue(bytes(1), 0, WriteEnd.More), "the next write is told")
        assertEquals(listOf(100L), conn.ends().map { it.written })
    }

    /** The peer has every byte and asked for no more before our FIN: it waits for no end, so nothing is owed. */
    @Test
    fun aFinishAfterThePeersStopOwesNothing() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        assertSame(Queued.All, stream.outbox.queue(bytes(100), 0, WriteEnd.More))
        conn.runHanded()
        conn.quiche.deliverAll()
        conn.quiche.stoppedByPeer(stream.id)
        assertSame<Queued>(Queued.All, stream.outbox.finishAsked())
        conn.runHanded()
        assertEquals(emptyList(), conn.ends())
    }

    /** The connection ends between a write's bytes reaching its queue and the queue reaching the loop. */
    @Test
    fun aWriteTheEndOvertookIsNotToldItsBytesAreTaken() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        conn.host.between = { conn.ends() }
        val answer = stream.outbox.queue(bytes(100), 0, WriteEnd.More)
        assertNotSame<Queued>(Queued.All, answer)
        assertIs<Queued.Ended>(answer)
    }

    /** An encoder ends the connection and has its close's report read before it returns: what the stream took before is in it. */
    @Test
    fun aReportReadWhileAnEncoderIsAtWorkListsWhatItsStreamTookBefore() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        assertSame(Queued.All, stream.outbox.queue(bytes(100), 0, WriteEnd.More))
        var told = emptyList<Long>()
        val answer = stream.outbox.place(Unit, Calling { told = conn.ends().map { it.written } }, WriteEnd.More)
        assertIs<Queued.Ended>(answer, "its own byte was never taken")
        assertEquals(listOf(100L), told)
        assertEquals(listOf(100L), conn.reported().map { it.written }, "the refused byte is not in a later report either")
        conn.settled("an encoder at work at the end")
    }

    /** The same with a stream our own reset ended while the encoder is at work, and the connection after it. */
    @Test
    fun aResetWhileAnEncoderIsAtWorkIsInTheReportBeforeTheEncoderReturns() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        assertSame(Queued.All, stream.outbox.queue(bytes(100), 0, WriteEnd.More))
        var told = emptyList<Long>()
        stream.outbox.place(
            Unit,
            Calling {
                stream.reset()
                told = conn.ends().map { it.written }
            },
            WriteEnd.More,
        )
        assertEquals(listOf(100L), told)
        conn.settled("a reset under an encoder at work")
    }

    /** What a queue still held is in the book before its memory goes back, so a factory that is slow to take it holds no report up. */
    @Test
    fun whatAQueueHeldIsInTheBookBeforeItsMemoryGoesBack() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        assertSame(Queued.All, stream.outbox.queue(bytes(100), 0, WriteEnd.More))
        var atFree = emptyList<Long>()
        conn.host.memory.onFree = { atFree = conn.reported().map { it.written } }
        conn.ends()
        assertEquals(listOf(100L), atFree)
    }

    /** A thread took the end of a queue on itself and has not said yet what the queue held: the report waits for it, and for no call at work. */
    @Test
    fun aReportWaitsForTheThreadThatIsEndingAQueueAndForNoCallAtWork(): Unit =
        recordedBlocking {
            val book = SendBook()
            book.begins()
            book.everyEndIsIn()
            val reports =
                book.ending {
                    val first = async(start = CoroutineStart.UNDISPATCHED) { book.everyEndIsIn() }
                    val second = async(start = CoroutineStart.UNDISPATCHED) { book.everyEndIsIn() }
                    assertTrue(!first.isCompleted && !second.isCompleted)
                    listOf(first, second)
                }
            reports.forEach { it.await() }
        }

    /** Each call that queued something hands the feed over once, also when the loop picked it up in between; one that is refused never again. */
    @Test
    fun aCallHandsItsQueueToTheLoopOnceAndARefusedOneNotAtAll() {
        val conn = Connection()
        val stream = conn.open(QuicStreamId(2L))
        conn.host.onHanded = { stream.outbox.fed() }
        stream.outbox.place(Unit, Calling {}, WriteEnd.More)
        assertEquals(1, conn.host.handOffs, "a value")
        stream.outbox.queue(bytes(10), 0, WriteEnd.More)
        assertEquals(2, conn.host.handOffs, "bytes")
        val ending = conn.open(QuicStreamId(6L))
        conn.host.onHanded = { ending.outbox.fed() }
        ending.outbox.place(Unit, Empty, WriteEnd.Finish)
        assertEquals(3, conn.host.handOffs, "our FIN with an empty value")
        val refused = conn.open(QuicStreamId(10L))
        conn.host.onHanded = { refused.outbox.fed() }
        conn.closes(GRACEFUL)
        assertIs<Queued.Ended>(refused.outbox.queue(bytes(1), 0, WriteEnd.More))
        val first = conn.host.handOffs
        assertTrue(first <= 4, "the first call past the close point may have been seen at work by the close: it says so once")
        repeat(5) {
            assertIs<Queued.Ended>(refused.outbox.queue(bytes(1), 0, WriteEnd.More))
            assertIs<Queued.Ended>(refused.outbox.place(Unit, Calling {}, WriteEnd.Finish))
            assertIs<Queued.Ended>(refused.outbox.finishAsked())
        }
        assertEquals(first, conn.host.handOffs, "a refused call has nothing for the loop")
        conn.runHanded()
        conn.quiche.deliverAll()
        conn.flushes()
        conn.ends()
    }

    /** More streams lost something than the book keeps: each stream it still lists is listed with all of its counts. */
    @Test
    fun aStreamTheBookNoLongerKeepsIsLeftOutWhole() {
        val conn = Connection()
        conn.quiche.window = 60
        val oldest = conn.open(QuicStreamId(2L))
        oldest.outbox.queue(bytes(100), 0, WriteEnd.More)
        conn.runHanded()
        oldest.reset()
        // Each of these had every byte quiche took acknowledged: only what its queue dropped is owed.
        repeat(SendBook.MOST_KEPT + 1) { n ->
            val one = conn.open(QuicStreamId(6L + 4L * n))
            one.outbox.queue(bytes(100), 0, WriteEnd.More)
            conn.runHanded()
            conn.quiche.deliverAll()
            one.reset()
        }
        for (one in conn.ends()) {
            val of = conn.quiche.of(one.stream)
            assertEquals(listOf(100L, of.sent, of.acked), listOf(one.written, one.sent, one.acked), "${one.stream}")
        }
    }

    private class Run(
        private val random: Random,
    ) {
        private val conn = Connection()
        private val streams = ArrayList<Stream>()

        fun check(name: String) {
            repeat(random.nextInt(5, 60)) { step() }
            when (random.nextInt(3)) {
                0 -> conn.closes(CloseChoice.Immediate(QuicError.NoError))
                1 -> {
                    conn.closes(GRACEFUL)
                    repeat(random.nextInt(20)) { step() }
                    conn.flushes()
                }
                else -> Unit
            }
            val drained = (conn.life.view() as? Life.Handed)?.outcome === CloseOutcome.Drained
            val report = conn.ends()
            val expected =
                streams.mapNotNull { one ->
                    val of = conn.quiche.of(one.id)
                    if (of.acked < one.outbox.queuedEver()) one.id.id to listOf(one.outbox.queuedEver(), of.sent, of.acked) else null
                }
            val told = report.map { it.stream.id to listOf(it.written, it.sent, it.acked) }
            val owingBytes = told.filter { (_, counts) -> counts[2] < counts[0] }
            assertEquals(expected.toMap(), owingBytes.toMap(), name)
            for (one in report) assertTrue(one.acked <= one.sent && one.sent <= one.written, "$name: ${one.stream}")
            // A stream listed with every byte acknowledged ended with a finish that is not known to have arrived.
            for ((id, _) in told - owingBytes.toSet()) {
                val of = conn.quiche.of(QuicStreamId(id))
                assertTrue(!of.finAcked && !of.reset, "$name: stream $id came to its end")
                // A stop met by a queue the loop had not served once: nobody can tell the queue before its first turn.
                assertTrue(!of.stopped || of.written == 0L, "$name: the peer of stream $id asked for no more")
            }
            val lostEnds = streams.filter { it.finished && !it.ended && !conn.quiche.of(it.id).fin && !it.sawOver }
            for (one in lostEnds) assertTrue(told.any { it.first == one.id.id }, "$name: the finish of ${one.id} never left")
            if (drained) assertTrue(expected.all { (id, _) -> streams.first { it.id.id == id }.ended }, "$name: drained with bytes owed")
            conn.settled(name)
            assertEquals(0, conn.host.memory.live(), "$name: chunks out")
        }

        private fun step() {
            if (streams.isEmpty() || random.nextInt(8) == 0) {
                val n = streams.size.toLong()
                streams += conn.open(QuicStreamId(if (random.nextBoolean()) n * 4 + 2 else n * 4))
                return
            }
            val one = streams.random(random)
            when (random.nextInt(12)) {
                0, 1, 2 -> one.write(random.nextInt(1, 5_000), WriteEnd.More)
                3 -> one.write(if (random.nextBoolean()) 0 else random.nextInt(5_000), WriteEnd.Finish)
                4 -> if (random.nextInt(3) == 0) one.reset()
                5 ->
                    if (random.nextInt(3) == 0) {
                        conn.quiche.stoppedByPeer(one.id)
                        if (one.outbox.isOpen()) one.ended = true
                        if (conn.quiche.of(one.id).stopped) one.ended = true
                    }
                6 -> conn.quiche.window = random.nextInt(0, 6_000)
                7, 8 -> conn.runHanded()
                9 -> conn.quiche.packet(random.nextInt(1, 4_000))
                10 -> conn.quiche.acknowledge(random.nextInt(1, 4_000))
                else -> {
                    conn.table.receiveEnded(one.id, Side.Finished)
                    conn.quiche.peerFinished(one.id)
                }
            }
            conn.table.wake()
        }
    }

    /** One stream's queue, and what its caller did. */
    private class Stream(
        val id: QuicStreamId,
        val outbox: StreamOutbox,
        private val table: StreamTable,
    ) {
        var finished = false

        /** Reset by us, or stopped by the peer: its end is not our FIN. */
        var ended = false
        var sawOver = false

        fun write(
            size: Int,
            end: WriteEnd,
        ) {
            // The queue copies what it takes: the write's bytes stay the writer's.
            val written = bytes(size)
            val sent = outbox.queue(written, 0, end)
            written.freeNativeMemory()
            if (sent is Queued.Ended) sawOver = true
            if (sent === Queued.All && end == WriteEnd.Finish) finished = true
        }

        fun reset() {
            ended = true
            outbox.resetHere()
            table.resetBothWays(id, QuicAppErrorCode(7L))
        }
    }

    private class Connection {
        val quiche = PlainQuiche()
        private val q = QuicheConnRef(quiche, QuicheConn(1L))
        private val book = SendBook()
        val table = StreamTable(q, StreamIo(q, testDriverActions()), QuicRole.Client, DRAINS, EarlyCopy.Off, book)
        val life =
            ConnLife(q, Linger(BufferPool.io, ConnCounts()), GRACEFUL, BufferPool.io, testDriverActions()) {
                ConnEnd.IdleTimeout(LocalStall.Unsupported)
            }
        val host = Host(book, life)
        private val queues = ArrayList<StreamOutbox>()

        fun open(id: QuicStreamId): Stream {
            table.entry(id)
            quiche.of(id)
            val outbox = StreamOutbox(host, id, SenderGate(HandClock().clocks())).also { queues += it }
            return Stream(id, outbox, table)
        }

        fun closes(choice: CloseChoice) = life.close(choice, END, Nanos(0L), table::closePoint)

        fun flushes() {
            life.flushStep(Nanos(1L), table::holdsWritten)
        }

        fun runHanded() {
            while (host.handed.isNotEmpty()) {
                val feeds = host.handed.toList()
                host.handed.clear()
                for (queue in queues) queue.fed()
                for (feed in feeds) (feed as OutboxFeed).drainAndPark(table)
            }
        }

        /** Nothing is owed to the loop, and no call or queue is still to say what became of its bytes. */
        fun settled(name: String) = assertSame(Untaken.None, book.untaken(), name)

        /** The end in the order the connection makes it: the account, then what is queued is refused, then the streams are told. */
        fun ends(): List<com.ditchoom.quic.quiche.core.conn.StreamAccount> {
            val account = UndeliveredStreams.of(table)
            life.end(END)
            host.over = true
            while (host.handed.isNotEmpty()) host.handed.removeFirst().gone(END)
            table.endAll(END)
            life.linger.done()
            return account.list().also { reported = account::list }
        }

        /** The report as a later close reads it. */
        var reported: () -> List<com.ditchoom.quic.quiche.core.conn.StreamAccount> = { UndeliveredStreams.of(table).list() }
            private set
    }

    private class Host(
        override val book: SendBook,
        private val life: ConnLife,
    ) : OutboxHost {
        val handed = ArrayDeque<ConnWork>()
        var over = false

        /** Runs once, after the next call has looked whether the connection takes bytes and before it acts on it. */
        var between: () -> Unit = {}

        val memory = TrackedFactory()
        override val sentInline = InlineRun()
        override val bufferFactory: BufferFactory get() = memory.also { copying.also { copying = {} }() }

        /** Runs once, as the next call that was let in is about to copy bytes of the heap into its queue. */
        var copying: () -> Unit = {}

        override fun end(): EdgeEnd = EdgeEnd.Open

        override fun closePoint(): ClosePoint {
            val seen = if (life.view() is Life.Closing) ClosePoint.Past(END) else ClosePoint.Before
            between.also { between = {} }()
            return seen
        }

        var handOffs = 0

        /** The loop picks up what was handed to it before the call goes on. */
        var onHanded: () -> Unit = {}

        override fun handToLoop(work: ConnWork) {
            handOffs++
            if (over) work.gone(END) else handed += work
            onHanded()
        }
    }

    /** The send side of quiche's streams: what it holds, puts into packets, hears acknowledged, and lets go. */
    private class PlainQuiche(
        private val stub: StubQuicheApi = StubQuicheApi(),
    ) : QuicheApi by stub {
        class Send {
            var written = 0L
            var sent = 0L
            var acked = 0L
            var fin = false
            var finSent = false
            var finAcked = false
            var stopped = false
            var reset = false
            var peerOver = false
            var held = true

            val cut get() = stopped || reset

            fun letGo() {
                if (peerOver && (finAcked || cut)) held = false
            }
        }

        private val streams = HashMap<Long, Send>()

        /** How much each stream takes at once. */
        var window = 3_000

        fun of(id: QuicStreamId): Send = streams.getOrPut(id.id) { Send().also { it.peerOver = id.id and 2L != 0L } }

        fun peerFinished(id: QuicStreamId) {
            of(id).peerOver = true
        }

        fun stoppedByPeer(id: QuicStreamId) {
            val one = of(id)
            if (!one.held || one.cut || one.finAcked) return
            one.stopped = true
            stub.writableStreams.addLast(id.id)
        }

        fun packet(most: Int) {
            for (one in streams.values) {
                if (one.cut) continue
                one.sent = minOf(one.written, one.sent + most)
                if (one.fin && one.sent == one.written) one.finSent = true
            }
        }

        fun acknowledge(most: Int) {
            for ((id, one) in streams) {
                if (one.cut || !one.held) continue
                val room = one.written < one.acked + window
                one.acked = minOf(one.sent, one.acked + most)
                if (one.finSent && one.acked == one.written) one.finAcked = true
                one.letGo()
                if (!one.fin && !room) stub.writableStreams.addLast(id)
            }
        }

        fun deliverAll() {
            packet(Int.MAX_VALUE)
            acknowledge(Int.MAX_VALUE)
        }

        override fun connStreamSendStep(
            conn: QuicheConn,
            stream: QuicStreamId,
            buf: Long,
            bufLen: Int,
            fin: Boolean,
        ): StreamSendStep {
            val one = of(stream)
            if (!one.held) return StreamSendStep.of(QUICHE_ERR_DONE) { QuicAppErrorCode(0L) }
            if (one.stopped) {
                one.letGo()
                return StreamSendStep.stopped(QuicAppErrorCode(0L))
            }
            val takes = minOf(bufLen.toLong(), maxOf(one.acked + window - one.written, 0L)).toInt()
            if (takes == 0 && bufLen > 0) return StreamSendStep.of(QUICHE_ERR_DONE) { QuicAppErrorCode(0L) }
            one.written += takes
            if (fin && takes == bufLen) one.fin = true
            return StreamSendStep.taken(takes)
        }

        override fun connStreamCapacity(
            conn: QuicheConn,
            stream: QuicStreamId,
        ): Long {
            val one = of(stream)
            if (!one.held) return QUICHE_ERR_INVALID_STREAM_STATE.toLong()
            if (!one.stopped) return 1L
            one.letGo()
            return QUICHE_ERR_STREAM_STOPPED.toLong()
        }

        override fun connStreamShutdown(
            conn: QuicheConn,
            streamId: QuicStreamId,
            direction: Int,
            err: Long,
        ): Int {
            val one = of(streamId)
            if (direction == 1 && one.held && !one.cut && !one.finAcked) {
                one.reset = true
                one.letGo()
            }
            return 0
        }

        override fun connStreamSendCount(
            conn: QuicheConn,
            stream: Long,
            which: Int,
        ): Long {
            val one = of(QuicStreamId(stream))
            return if (!one.held) NO_STREAM_COUNT else listOf(one.written, one.sent, one.acked)[which]
        }

        override fun connStreamDataUnacknowledged(conn: QuicheConn): Boolean =
            streams.values.any { it.held && !it.cut && (it.acked < it.written || (it.fin && !it.finAcked)) }
    }

    /** Runs [during] while it encodes its one byte. */
    private class Calling(
        private val during: () -> Unit,
    ) : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            during()
            buffer.writeByte(1)
        }
    }

    private object Empty : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) = Unit
    }

    private companion object {
        const val SEEDS = 2_000

        /** One loop's memory for every run: each run is alone on it, and gives it back before the next. */
        val DRAINS = testLoopMemory().drains
        val END: ConnEnd = ConnEnd.NoErrorRecorded
        val GRACEFUL = CloseChoice.Graceful(1_000L, DrainUntil.Acknowledged)

        fun bytes(size: Int): PlatformBuffer =
            BufferFactory.deterministic().allocate(maxOf(size, 1).bytes).apply {
                setLimit(size)
            }
    }
}
