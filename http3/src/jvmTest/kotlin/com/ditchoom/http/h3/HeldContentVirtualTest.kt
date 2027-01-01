@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Authority
import com.ditchoom.http.CallEvents
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Lane
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.http.testkit.HeldContent
import com.ditchoom.http.testkit.HeldContentContract
import com.ditchoom.http.testkit.HeldContentRig
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.readAll
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.FlowWindow
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.quic.quiche.core.edge.End as Side

/**
 * What an HTTP/3 connection takes in of content nobody reads, over real quiche on a virtual clock: [HeldContentContract] for its client and
 * its server, and what unread answers leave of the connection's window for the other calls.
 */
class HeldContentVirtualTest {
    private fun options(
        stream: ByteCount = 1.MiB,
        connection: ByteCount = 10.MiB,
        most: ByteCount = 128.MiB,
    ): QuicClientOptions =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withFlowControl(
                FlowControl.Default
                    .withInitialMaxData(connection)
                    .withMaxConnectionWindow((FlowWindow.of(most) as FlowWindow.Made.Ok).window)
                    .withInitialMaxStreamDataBidiLocal(stream)
                    .withInitialMaxStreamDataBidiRemote(stream),
            )

    /** An application that hears a call: it keeps every piece until it [reads], and closes each as it comes from then on. */
    private class App : CallEvents {
        private val kept = ArrayDeque<ByteSegments>()
        private var unread = Int.MAX_VALUE
        var got = 0L
        var ends = 0
        val began = CompletableDeferred<Unit>()
        val over = CompletableDeferred<Failure>()

        /** Reads what is there, and what comes. */
        fun reads() = readsAllBut(0)

        /** As [reads], and keeps the last piece until the next is there. */
        fun readsAllButTheLast() = readsAllBut(1)

        private fun readsAllBut(count: Int) {
            unread = count
            while (kept.size > count) kept.removeFirst().close()
        }

        override fun started() = Unit

        override fun requestMoved() = Unit

        override fun requestLeft() = Unit

        override fun requestStopped(code: EndCode) = Unit

        override fun notProcessed(why: Failure) {
            ends++
            over.complete(why)
        }

        override fun head(response: ReceivedHead) {
            began.complete(Unit)
        }

        override fun piece(content: ByteSegments) {
            got += content.size.inWholeBytes
            kept.addLast(content)
            readsAllBut(unread)
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            ends++
            over.complete(end)
        }
    }

    private fun get(path: String): RequestHead {
        val fields = FieldList(BufferFactory.deterministic())
        fields.add(FieldName("host"), "localhost")
        return RequestHead(Method.Get, RequestTarget(path), HttpVersion.Http3, fields)
    }

    /** The server's side of the connection a test made last. */
    private lateinit var served: QuicConnection

    /** A client and a server on [options]; the server answers each request as [answer] says. */
    private fun connected(
        options: QuicClientOptions,
        answer: suspend Http3ServerExchange.() -> Responded,
        use: suspend CoroutineScope.(VirtualPair, Http3Connection) -> Unit,
    ) = VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
        val accepted = async { pair.accept() }
        pair.until { accepted.isCompleted }
        val server = accepted.await().public()
        served = server
        val client = pair.client.connection.public()
        val serving = launch { server.serveHttp3(pair.serving()) { answer() } }
        val ready = CompletableDeferred<Http3Connection>()
        val using =
            launch {
                client.overHttp3 {
                    ready.complete(this)
                    awaitCancellation()
                }
            }
        pair.until { ready.isCompleted }
        use(pair, ready.await())
        using.cancel()
        serving.cancel()
        pair.runs(1.seconds)
    }

    private fun CoroutineScope.lane(
        on: Http3Connection,
        options: QuicClientOptions,
    ) = Http3Lane(on, this, Scheme.Https, options.flowControl.initialMaxStreamDataBidiLocal)

    /** The readers hop through the pair's dispatcher once a read, so they go before its clock. */
    private suspend fun VirtualPair.until(done: () -> Boolean) =
        runUntil(within = 60.seconds, ready = VirtualPair.ReadyCoroutines.GoFirst, done = done)

    private suspend fun VirtualPair.runs(time: Duration) {
        val over = now() + time.inWholeNanoseconds
        runUntil(within = time, ready = VirtualPair.ReadyCoroutines.GoFirst) { now() >= over }
    }

    private fun VirtualPair.bytesFrom(side: Side): Long = sent.filter { it.from == side }.sumOf { it.bytes.size.toLong() }

    private fun block(size: Int): PlatformBuffer =
        BufferFactory.deterministic().allocate(size.bytes).also {
            repeat(size) { _ -> it.writeByte(0x61) }
            it.resetForRead()
        }

    private suspend fun writes(
        content: ByteCount,
        each: ByteCount,
        write: suspend (PlatformBuffer) -> Outcome<Unit, Failure>,
    ) {
        val piece = block(each.toIntOrThrow())
        try {
            var left = content.inWholeBytes
            while (left > 0) {
                piece.position(0)
                piece.setLimit(minOf(left, each.inWholeBytes).toInt())
                left -= piece.remaining()
                write(piece).fold({ }, { throw AssertionError("write: $it") })
            }
        } finally {
            piece.freeNativeMemory()
        }
    }

    private fun answers(
        content: ByteCount,
        each: ByteCount = 16.KiB,
    ): suspend Http3ServerExchange.() -> Responded = { respond(h3Head(Status(200), Fields.Empty)) { writes(content, each) { write(it) } } }

    /** The client's side: a call whose app keeps every piece. The peer's queue is its handshake. */
    private class UnreadAnswer(
        override val bound: ByteCount,
    ) : HeldContentRig {
        override val version = HttpVersion.Http3
        override val peersQueue = 16.KiB

        override suspend fun offer(
            content: ByteCount,
            each: ByteCount,
        ): HeldContent = HeldContentVirtualTest().unreadAnswer(bound, content, each)
    }

    private fun unreadAnswer(
        window: ByteCount,
        content: ByteCount,
        each: ByteCount,
    ): HeldContent {
        val options = options(stream = window)
        val app = App()
        var taken = 0L
        connected(options, answers(content, each)) { pair, connection ->
            lane(connection, options).begin(get("/big"), MessageContent.None, app).let { }
            pair.until { app.began.isCompleted }
            pair.runs(20.seconds)
            taken = pair.bytesFrom(Side.Server)
            app.reads()
            pair.until { app.over.isCompleted }
            assertEquals(End.PeerFinished, app.over.await())
        }
        return HeldContent(taken.bytes, app.got.bytes)
    }

    /** The server's side: a handler that has the request's head and does not read. */
    private class UnreadUpload(
        override val bound: ByteCount,
    ) : HeldContentRig {
        override val version = HttpVersion.Http3
        override val peersQueue = 16.KiB

        override suspend fun offer(
            content: ByteCount,
            each: ByteCount,
        ): HeldContent = HeldContentVirtualTest().unreadUpload(bound, content, each)
    }

    private fun unreadUpload(
        window: ByteCount,
        content: ByteCount,
        each: ByteCount,
        reading: suspend ReceiveStream.() -> Long = { count() },
    ): HeldContent {
        val began = CompletableDeferred<Unit>()
        val reads = CompletableDeferred<Unit>()
        var taken = 0L
        var read = 0L
        connected(options(stream = window), {
            began.complete(Unit)
            reads.await()
            read = request.body.reading()
            respond(h3Head(Status(200)))
        }) { pair, connection ->
            val call =
                launch {
                    connection
                        .request(
                            Method.Post,
                            Authority("localhost"),
                            RequestTarget("/up"),
                            headers = Fields.Empty,
                            body = { writes(content, each) { write(it) } },
                        ).close()
                }
            pair.until { began.isCompleted }
            pair.runs(20.seconds)
            taken = pair.bytesFrom(Side.Client)
            reads.complete(Unit)
            pair.until { call.isCompleted }
        }
        return HeldContent(taken.bytes, read.bytes)
    }

    @Test
    fun answer_contentNobodyReadsIsTakenUpToItsBoundAndComesWholeOnceItIsRead() =
        recordedBlocking { HeldContentContract(UnreadAnswer(1.MiB)).contentNobodyReadsIsTakenUpToItsBoundAndComesWholeOnceItIsRead() }

    @Test
    fun answer_contentInSmallWritesIsTakenUpToTheSameBound() =
        recordedBlocking { HeldContentContract(UnreadAnswer(64.KiB)).contentInSmallWritesIsTakenUpToTheSameBound() }

    @Test
    fun upload_contentNobodyReadsIsTakenUpToItsBoundAndComesWholeOnceItIsRead() =
        recordedBlocking { HeldContentContract(UnreadUpload(1.MiB)).contentNobodyReadsIsTakenUpToItsBoundAndComesWholeOnceItIsRead() }

    @Test
    fun upload_contentInSmallWritesIsTakenUpToTheSameBound() =
        recordedBlocking { HeldContentContract(UnreadUpload(64.KiB)).contentInSmallWritesIsTakenUpToTheSameBound() }

    private suspend fun ReceiveStream.count(): Long {
        var read = 0L
        readEach {
            read += remaining
            skip()
        }.let { }
        return read
    }

    /** The smallest window a server may give a request's body carries its head too, and is slow and goes on. */
    @Test
    fun anUploadInTheSmallestWindowComesWhole() =
        assertEquals(64.KiB, unreadUpload(ServerLimits.Default.withUnreadBody(1.KiB).unreadBody, 64.KiB, 700.bytes).read)

    /** The window bounds what waits, never what one read may ask for. */
    @Test
    fun anUploadOfManyWindowsIsReadInOneRead() {
        val came = unreadUpload(64.KiB, 1.MiB, 16.KiB) { readAll(2.MiB) { it.size.inWholeBytes }.getOrElse { throw AssertionError("$it") } }
        assertEquals(1.MiB, came.read)
    }

    /** A handler that keeps up has a wider window, and one that then stops gets no more than that, however long it waits. */
    @Test
    fun theWindowOfAnUploadGrowsOnlyWhileItIsRead() {
        val stops = CompletableDeferred<Unit>()
        val goesOn = CompletableDeferred<Unit>()
        var read = 0L
        connected(options(stream = 64.KiB), {
            request.body
                .readEach {
                    read += remaining
                    skip()
                    if (read >= 4.MiB.inWholeBytes && !stops.isCompleted) {
                        stops.complete(Unit)
                        goesOn.await()
                    }
                }.let { }
            respond(h3Head(Status(200)))
        }) { pair, connection ->
            val call =
                launch {
                    connection
                        .request(
                            Method.Post,
                            Authority("localhost"),
                            RequestTarget("/up"),
                            headers = Fields.Empty,
                            body = { writes(32.MiB, 16.KiB) { write(it) } },
                        ).close()
                }
            pair.until { stops.isCompleted }
            pair.runs(1.seconds)
            val waiting = pair.bytesFrom(Side.Client)
            assertTrue(waiting - read > 64.KiB.inWholeBytes, "the window grew while the handler read: ${waiting - read} wait")
            assertTrue(waiting < 32.MiB.inWholeBytes, "the client waits")
            pair.runs(20.seconds)
            assertTrue(pair.bytesFrom(Side.Client) - waiting < 16.KiB.inWholeBytes, "and no more while it does not")
            goesOn.complete(Unit)
            pair.until { call.isCompleted }
            assertEquals(32.MiB.inWholeBytes, read)
        }
    }

    /** Three answers of 256 KiB nobody reads take three quarters of the connection's window; the fourth is read and comes whole. */
    @Test
    fun anAnswerThatIsReadComesWholeBesideUnreadOnes() {
        val options = options(stream = 256.KiB, connection = 1.MiB, most = 1.MiB)
        connected(options, answers(4.MiB)) { pair, connection ->
            val lane = lane(connection, options)
            val unread = List(3) { App().also { lane.begin(get("/unread"), MessageContent.None, it).let { } } }
            pair.runs(5.seconds)
            val app = App().also { it.reads() }
            lane.begin(get("/read"), MessageContent.None, app).let { }
            pair.until { app.over.isCompleted }
            assertEquals(4.MiB.inWholeBytes, app.got)
            unread.forEach { it.reads() }
            pair.until { unread.all { it.over.isCompleted } }
        }
    }

    /**
     * What unread answers do to the calls beside them today, with a first connection window of ten stream windows, as the defaults have it:
     * nine leave room, and from the tenth on no call of the connection is answered until one of them is read. Over HTTP/2 they stop nobody.
     */
    @Test
    fun tenUnreadAnswersInSmallWindowsStopTheConnectionUntilOneIsRead() {
        val options = options(stream = 64.KiB, connection = 640.KiB)
        connected(options, answers(256.KiB)) { pair, connection ->
            val lane = lane(connection, options)
            val unread = ArrayList<App>()
            repeat(10) {
                assertTrue(lane.givesRoom(), "beside $it unread answers the server may send")
                unread.add(App().also { lane.begin(get("/"), MessageContent.None, it).let { } })
                pair.runs(1.seconds)
            }
            assertFalse(lane.givesRoom())
            val app = App().also { it.reads() }
            lane.begin(get("/"), MessageContent.None, app).let { }
            // Less than the minute after which this library's server gives up an answer nobody takes, which gives its credit back.
            pair.runs(30.seconds)
            assertEquals(0L, app.got, "nothing of it came")
            unread[0].reads()
            pair.until { app.over.isCompleted }
            unread.forEach { it.reads() }
            pair.until { unread.all { it.over.isCompleted } }
        }
    }

    /** With the default windows of QUIC the connection's grows as the answers come, and twenty of them (20 MiB, twice the first window) stop nobody. */
    @Test
    fun twentyUnreadAnswersInTheDefaultWindowsStopNobody() = unreadAnswersStopNobody(20, options(), 2.MiB)

    /** The windows an HTTP/3 client gets when its owner set none: the connection's is a stream's for each of a hundred calls from the start. */
    @Test
    fun ninetyEightUnreadAnswersInAClientsDefaultWindowsStopNobody() {
        val clients = options().forHttp3Client()
        assertEquals(100.MiB, clients.flowControl.initialMaxData)
        assertEquals(1.MiB, clients.flowControl.initialMaxStreamDataBidiLocal)
        unreadAnswersStopNobody(98, clients, 2.MiB)
    }

    /** A first connection window of a stream window for each of a hundred calls does not depend on that: the same small windows, 98 answers. */
    @Test
    fun aConnectionWindowForEveryStreamKeepsUnreadAnswersFromStoppingOthers() =
        unreadAnswersStopNobody(98, options(stream = 64.KiB, connection = 6400.KiB), 256.KiB)

    private fun unreadAnswersStopNobody(
        count: Int,
        options: QuicClientOptions,
        content: ByteCount,
    ) = connected(options, answers(content)) { pair, connection ->
        val lane = lane(connection, options)
        val unread = List(count) { App().also { lane.begin(get("/"), MessageContent.None, it).let { } } }
        pair.runs(5.seconds)
        assertEquals(count, unread.count { it.began.isCompleted }, "each has its stream")
        val app = App().also { it.reads() }
        lane.begin(get("/"), MessageContent.None, app).let { }
        pair.until { app.over.isCompleted }
        assertEquals(content.inWholeBytes, app.got)
        assertTrue(lane.givesRoom())
        unread.forEach { it.reads() }
        pair.until { unread.all { it.over.isCompleted } }
    }

    /** What `ClientConnection.peersTime` says: it stands still while unread answers fill the connection's window, and goes on from there. */
    @Test
    fun theServerHasNoRoomWhileUnreadAnswersFillTheConnectionsWindow() {
        val options = options(stream = 256.KiB, connection = 512.KiB, most = 512.KiB)
        connected(options, answers(2.MiB)) { pair, connection ->
            val lane = lane(connection, options)
            val now = Nanos(1_000_000_000_000L)
            assertEquals(now, lane.peersTime(now), "nothing came yet: it always had room")
            assertTrue(lane.givesRoom())
            val unread = List(6) { App().also { lane.begin(get("/unread"), MessageContent.None, it).let { } } }
            pair.runs(5.seconds)
            assertFalse(lane.givesRoom(), "it may send nothing")
            val stood = now.raw - lane.peersTime(now).raw
            pair.runs(30.seconds)
            assertEquals(stood + 30.seconds.inWholeNanoseconds, now.raw - lane.peersTime(now).raw, "nor later")
            unread.forEach { it.reads() }
            pair.until { unread.all { it.over.isCompleted } }
            assertTrue(lane.givesRoom())
            val inAll = lane.peersTime(now)
            pair.runs(3.seconds)
            assertEquals(inAll, lane.peersTime(now), "its time goes on")
        }
    }

    /**
     * Heads that need an insertion the server never sent, and content behind them until the connection's window is full: nobody can read that
     * content until the server says more, so it is the server that is silent.
     */
    @Test
    fun aServerWhoseHeadsWaitForItsOwnInsertionsHasTheTurn() {
        val options = options(stream = 256.KiB, connection = 512.KiB, most = 512.KiB)
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.until { accepted.isCompleted }
            val server = QuicLink(accepted.await().public(), ManualClock().config())
            val section = BufferFactory.deterministic().allocate(16.bytes)
            HandwrittenQpack.prefix(section, requiredInsertCount = 1, base = 1)
            HandwrittenQpack.integer(section, 0, prefixBits = 6, flags = 0x80)
            section.resetForRead()
            val head = H3Wire.ints(section)
            val answering =
                launch {
                    server
                        .acceptEachStream(ReceiveAbandoned.Nobody) { stream ->
                            if (stream.streamId.id % 4 != 0L) return@acceptEachStream
                            Http3StreamWriter.writeFrame(stream, Http3Frame.Headers(H3Wire.chunk(head).fold({ it }, { error("$it") })))
                            writes(1.MiB, 16.KiB) { piece ->
                                Http3StreamWriter.writeBody(stream, piece, Http3DataPiece(), SendEnd.More, stream.writePolicy)
                                Outcome.ok(Unit)
                            }
                        }.let { }
                }
            val ready = CompletableDeferred<Http3Connection>()
            val using =
                launch {
                    pair.client.connection.public().overHttp3 {
                        ready.complete(this)
                        awaitCancellation()
                    }
                }
            pair.until { ready.isCompleted }
            val lane = lane(ready.await(), options)
            val calls = List(4) { App().also { lane.begin(get("/"), MessageContent.None, it).let { } } }
            pair.runs(5.seconds)
            assertTrue(calls.none { it.began.isCompleted || it.over.isCompleted }, "the heads wait")
            assertFalse(
                pair.client.connection
                    .public()
                    .let { (it as com.ditchoom.quic.PeerRoom).givesRoom() },
                "the connection's window is full",
            )
            val now = Nanos(1_000_000_000_000L)
            val before = lane.peersTime(now)
            pair.runs(30.seconds)
            assertTrue(lane.givesRoom())
            assertEquals(before, lane.peersTime(now), "the server's time goes on")
            using.cancel()
            answering.cancel()
            pair.runs(1.seconds)
            server.releasePool()
        }
    }

    /** What an answer left unread took of the connection's window is given back as its call is left, or eight of these would shut it. */
    @Test
    fun answersThatAreLeftUnreadGiveTheirCreditBack() {
        val options = options(stream = 256.KiB, connection = 1.MiB, most = 1.MiB)
        connected(options, answers(4.MiB)) { pair, connection ->
            val lane = lane(connection, options)
            repeat(20) {
                val app = App()
                val call = lane.begin(get("/unread"), MessageContent.None, app)
                pair.runs(1.seconds)
                call.leave()
                pair.until { app.over.isCompleted }
                app.reads()
            }
            val app = App().also { it.reads() }
            lane.begin(get("/read"), MessageContent.None, app).let { }
            pair.until { app.over.isCompleted }
            assertEquals(4.MiB.inWholeBytes, app.got)
            assertTrue(lane.givesRoom())
        }
    }

    /** The connection's end is told to a call whose app does not read, as on HTTP/1.1 and HTTP/2: whoever ends the connection waits for that. */
    @Test
    fun aCallWhoseAnswerIsUnreadHearsTheConnectionsEnd() {
        val options = options()
        connected(options, answers(4.MiB)) { pair, connection ->
            // As the connector's: the calls and the watches of the lane, ended with it.
            val calls = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            try {
                val lane = calls.lane(connection, options).watching()
                val app = App()
                lane.begin(get("/unread"), MessageContent.None, app).let { }
                pair.runs(5.seconds)
                assertFalse(app.over.isCompleted)
                lane.abort()
                val ended = calls.launch { lane.awaitEnd().let { } }
                pair.until { ended.isCompleted }
                assertTrue(app.over.isCompleted, "its last event comes before the connection's end is told")
                app.reads()
            } finally {
                calls.cancel()
            }
        }
    }

    /** All of an answer that came before its connection ended is handed to an app that had read none of it, and its end once. */
    @Test
    fun anUnreadAnswerThatCameWholeIsWholeAfterTheConnectionsEnd() {
        val options = options()
        val whole = 900.KiB
        connected(options, answers(whole)) { pair, connection ->
            val calls = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            try {
                val lane = calls.lane(connection, options).watching()
                val app = App()
                lane.begin(get("/unread"), MessageContent.None, app).let { }
                pair.runs(5.seconds)
                assertFalse(app.over.isCompleted)
                assertTrue(app.got < whole.inWholeBytes / 2, "the lane waits for the reader")
                launch { served.abort(QuicAppErrorCode(Http3ErrorCode.NO_ERROR)) }
                pair.until { app.over.isCompleted }
                assertEquals(whole.inWholeBytes, app.got)
                assertEquals(End.PeerFinished, app.over.await())
                pair.runs(1.seconds)
                assertEquals(1, app.ends)
                app.reads()
            } finally {
                calls.cancel()
            }
        }
    }

    /** An app that keeps each piece until it has the next, over the smallest windows. */
    @Test
    fun anAnswerComesWholeToAReaderThatKeepsOnePiece() {
        for (window in listOf(1.KiB, 16.KiB, 64.KiB)) {
            val options = options(stream = window)
            connected(options, answers(64.KiB, each = 700.bytes)) { pair, connection ->
                val app = App().also { it.readsAllButTheLast() }
                lane(connection, options).begin(get("/small"), MessageContent.None, app).let { }
                pair.until { app.over.isCompleted }
                assertEquals(64.KiB.inWholeBytes, app.got, "a window of $window")
                app.reads()
            }
        }
    }
}
