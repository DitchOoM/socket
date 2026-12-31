package com.ditchoom.http.h2

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Submit
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.testkit.ConstantBody
import com.ditchoom.sansio.testkit.view
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.transport
import com.ditchoom.transport.TransportConfig
import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.handler.codec.http2.DefaultHttp2DataFrame
import io.netty.handler.codec.http2.DefaultHttp2GoAwayFrame
import io.netty.handler.codec.http2.DefaultHttp2Headers
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2FrameCodecBuilder
import io.netty.handler.codec.http2.Http2HeadersFrame
import io.netty.handler.codec.http2.Http2MultiplexHandler
import io.netty.handler.codec.http2.Http2Settings
import io.netty.handler.codec.http2.Http2SettingsFrame
import io.netty.handler.codec.http2.Http2StreamChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The client against a real HTTP/2 server: Netty's h2c with prior knowledge (RFC 9113 §3.3), over this library's own
 * TCP transport (`TcpConnection.transport`) and a sans-io Session. GET, a POST echoed with trailers both ways, a body
 * larger than every window (the client's credit), an upload larger than the server's windows (stall and resume),
 * RST_STREAM, GOAWAY mid-flight, and the server's view of the client's SETTINGS (push disabled).
 */
class NettyInteropTest {
    private val group = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
    private val clientSettings = ConcurrentLinkedQueue<Http2Settings>()

    /** `/hold`'s answer, run when the test says: the server keeps that stream open until then. */
    private val held = CompletableDeferred<() -> Unit>()

    /** `/late`'s body, sent when the test says: from the request on until then, the server reads nothing of its connection. */
    private val late = CompletableDeferred<() -> Unit>()
    private val server: Channel =
        ServerBootstrap()
            .group(group)
            .channel(NioServerSocketChannel::class.java)
            .childHandler(
                object : ChannelInitializer<SocketChannel>() {
                    override fun initChannel(ch: SocketChannel) {
                        ch.pipeline().addLast(
                            Unread(),
                            Http2FrameCodecBuilder.forServer().initialSettings(Http2Settings().maxConcurrentStreams(100)).build(),
                            Http2MultiplexHandler(
                                object : ChannelInitializer<Http2StreamChannel>() {
                                    override fun initChannel(stream: Http2StreamChannel) {
                                        stream.pipeline().addLast(StreamHandler(held, late))
                                    }
                                },
                            ),
                            object : ChannelInboundHandlerAdapter() {
                                override fun channelRead(
                                    ctx: ChannelHandlerContext,
                                    msg: Any,
                                ) {
                                    if (msg is Http2SettingsFrame) clientSettings.add(msg.settings())
                                    io.netty.util.ReferenceCountUtil
                                        .release(msg)
                                }
                            },
                        )
                    }
                },
            ).bind(InetSocketAddress("127.0.0.1", 0))
            .sync()
            .channel()
    private val port = (server.localAddress() as InetSocketAddress).port

    @AfterTest
    fun stop() {
        server.close().sync()
        group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync()
    }

    /** First on a connection of the server: what arrives while it is [closed] is read by nobody until it opens. On the event loop. */
    private class Unread : ChannelInboundHandlerAdapter() {
        private val waiting = ArrayDeque<Any>()
        private var closed = false

        fun close() {
            closed = true
        }

        fun open(ctx: ChannelHandlerContext) {
            closed = false
            while (waiting.isNotEmpty()) ctx.fireChannelRead(waiting.removeFirst())
            ctx.fireChannelReadComplete()
        }

        override fun channelRead(
            ctx: ChannelHandlerContext,
            msg: Any,
        ) {
            if (closed) waiting.addLast(msg) else ctx.fireChannelRead(msg)
        }

        override fun handlerRemoved(ctx: ChannelHandlerContext) {
            while (waiting.isNotEmpty()) {
                io.netty.util.ReferenceCountUtil
                    .release(waiting.removeFirst())
            }
        }
    }

    /** One stream of the server: reads the request whole, then answers by path. */
    private class StreamHandler(
        private val held: CompletableDeferred<() -> Unit>,
        private val late: CompletableDeferred<() -> Unit>,
    ) : ChannelInboundHandlerAdapter() {
        private var path = ""
        private var received = 0L
        private val body = StringBuilder()
        private var trailer = ""

        override fun channelRead(
            ctx: ChannelHandlerContext,
            msg: Any,
        ) {
            var end = false
            when (msg) {
                is Http2HeadersFrame -> {
                    val h = msg.headers()
                    if (h.path() != null) path = h.path().toString() else trailer = h.get("x-request-trailer")?.toString() ?: ""
                    end = msg.isEndStream
                }
                is Http2DataFrame -> {
                    received += msg.content().readableBytes()
                    if (received <= 4096) body.append(msg.content().toString(Charsets.UTF_8))
                    end = msg.isEndStream
                    msg.release()
                }
                else ->
                    io.netty.util.ReferenceCountUtil
                        .release(msg)
            }
            if (end) answer(ctx)
        }

        private fun answer(ctx: ChannelHandlerContext) {
            val ch = ctx.channel()

            fun head(
                vararg extra: Pair<String, String>,
                endStream: Boolean = false,
            ) {
                val h = DefaultHttp2Headers().status("200")
                for ((n, v) in extra) h.add(n, v)
                ch.write(DefaultHttp2HeadersFrame(h, endStream))
            }

            fun data(
                text: String,
                endStream: Boolean,
            ) = ch.write(DefaultHttp2DataFrame(Unpooled.copiedBuffer(text, Charsets.UTF_8), endStream))
            when (path) {
                "/hello" -> {
                    head("content-length" to "5", "content-type" to "text/plain")
                    data("hello", true)
                }
                "/echo" -> {
                    head("content-type" to "text/plain")
                    data(body.toString(), false)
                    ch.write(
                        DefaultHttp2HeadersFrame(
                            DefaultHttp2Headers().add("x-sum", received.toString()).add("x-echo-trailer", trailer),
                            true,
                        ),
                    )
                }
                "/big" -> {
                    head()
                    val chunk = "b".repeat(16_384)
                    repeat(BIG / chunk.length - 1) { data(chunk, false) }
                    data(chunk, true)
                }
                "/late" -> {
                    val unread = ch.parent().pipeline().context(Unread::class.java)
                    (unread.handler() as Unread).close()
                    head()
                    val chunk = "l".repeat(16_384)
                    val window = H2Settings.Default.streamWindow.inWholeBytes / chunk.length
                    late.complete {
                        ch.eventLoop().execute {
                            // A whole window. Once the last of it is out, the server reads what the client sent meanwhile.
                            for (i in 1 until window) data(chunk, false)
                            data(chunk, false).addListener { unread.executor().execute { (unread.handler() as Unread).open(unread) } }
                            ch.flush()
                        }
                    }
                }
                "/upload" -> {
                    head()
                    data(received.toString(), true)
                }
                "/hold" ->
                    held.complete {
                        ch.eventLoop().execute {
                            head()
                            data("held", true)
                            ch.flush()
                        }
                    }
                "/reset" -> ch.write(DefaultHttp2ResetFrame(Http2Error.REFUSED_STREAM))
                "/goaway" -> {
                    ch.parent().writeAndFlush(DefaultHttp2GoAwayFrame(Http2Error.NO_ERROR))
                    head()
                    data("after goaway", true)
                }
                else -> head(endStream = true)
            }
            ch.flush()
        }
    }

    // ── the client side ──────────────────────────────────────────────────────────────────────────────────────────

    private class Factory(
        private val settings: H2Settings,
    ) : MachineFactory {
        lateinit var client: H2Client

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = H2Client(settings, Scheme.Http, BufferFactory.managed()).also { client = it }

        override fun verdict(end: Failure): Failure = client.verdict(end)
    }

    private class Result(
        val status: Int,
        val body: String,
        val bodyBytes: Long,
        val end: End,
        val trailers: Map<String, String>,
    )

    /** One exchange as an operation: sent on the lane, settled when its events end. */
    private class Exchange(
        private val factory: Factory,
        private val session: Session,
        private val head: RequestHead,
        private val content: MessageContent,
        /** Until it is complete the pieces are held. */
        private val reads: CompletableDeferred<Unit> = CompletableDeferred(Unit),
    ) : Op(),
        ResponseEvents<ReceivedHead> {
        private val held = ConcurrentLinkedQueue<ByteSegments>()
        val windowHeld = CompletableDeferred<Unit>()

        override fun save(into: CallBuilder) = Unit

        var seq = Seq(-1)
        val done = CompletableDeferred<Result>()
        val opened = CompletableDeferred<H2Open>()
        private var status = 0
        private val body = StringBuilder()
        private var bytes = 0L

        override fun run(now: Nanos) {
            opened.complete(factory.client.send(head, content, this))
        }

        override fun settled(outcome: OpResult) = Unit

        /** The session's end; the exchange's is the one with trailers. Either finishes the call. */
        override fun ended(end: Failure) = ended(end.asEnd(), Fields.Empty)

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            val shown =
                (0 until trailers.size).associate {
                    trailers.name(it).text to
                        trailers.value(it).let { v -> v.readText(v.remaining()) }
                }
            if (done.complete(Result(status, body.toString(), bytes, end, shown)) && seq.raw >= 0) {
                session.settle(seq, OpResult(0)).let { }
            }
        }

        override fun head(response: ReceivedHead) {
            status = response.status.code
        }

        override fun piece(content: ByteSegments) {
            val b = content.view()
            bytes += b.remaining()
            if (body.length < 4096) body.append(b.readText(b.remaining()))
            held.add(content)
            if (bytes >= H2Settings.Default.streamWindow.inWholeBytes) windowHeld.complete(Unit)
            if (reads.isCompleted) letGo()
        }

        fun letGo() {
            while (true) (held.poll() ?: return).close()
        }
    }

    /** Pieces of [size] octets, [count] of them, offered as the connection takes them. */
    private class Upload(
        size: Int,
        count: Int,
        private val trailers: Fields = Fields.Empty,
    ) : MessageContent {
        private val pieces: List<ConstantBody> = List(count) { ConstantBody(buffer(ByteArray(size) { 'u'.code.toByte() })) }
        private var next = 0
        private var finished = false

        override fun writeTo(out: ContentOutlet) {
            while (next < pieces.size) {
                if (!out.offer(pieces[next])) return
                next++
            }
            if (!finished && out.finish(trailers) == Put.Taken) finished = true
        }
    }

    private class Connection(
        port: Int,
        settings: H2Settings = H2Settings.Default,
    ) {
        val factory = Factory(settings)
        val session = Session(factory, Limits.Default, Reconnect.Never)
        val closed =
            kotlinx.coroutines.CoroutineScope(Dispatchers.Default).async {
                session.runOn(
                    TcpConnection.transport(Dial("127.0.0.1", port), ClientTls.Plaintext, config = TransportConfig.Default.leaked()),
                )
            }

        fun exchange(
            head: RequestHead,
            content: MessageContent = MessageContent.None,
            reads: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        ): Exchange {
            val op = Exchange(factory, session, head, content, reads)
            session.reserve(op, { error("full") }, { error("ended $it") }) { op.seq = it }
            check(session.submit(op.seq) == Submit.Queued)
            return op
        }

        suspend fun close(): Failure {
            val op =
                object : Op() {
                    override fun save(into: CallBuilder) = Unit

                    override fun run(now: Nanos) = factory.client.close()

                    override fun settled(outcome: OpResult) = Unit

                    override fun ended(end: Failure) = Unit
                }
            var seq = Seq(-1)
            session.reserve(op, { error("full") }, { error("ended $it") }) { seq = it }
            check(session.submit(seq) == Submit.Queued)
            return kotlinx.coroutines.withTimeoutOrNull(10.seconds) { closed.await() }?.last
                ?: error("the session did not end after close: ${factory.client}")
        }
    }

    private fun get(path: String) = request(Method.Get, path, "host" to "127.0.0.1")

    @Test
    fun getPostWithTrailersAndManyStreamsAtOnce() =
        runBlocking<Unit> {
            val c = Connection(port)
            val hello = c.exchange(get("/hello"))
            val r = withTimeout(10.seconds) { hello.done.await() }
            assertEquals(200, r.status, "ended ${r.end}")
            assertEquals("hello", r.body, "ended ${r.end}, ${r.bodyBytes} octets")
            assertIs<End.PeerFinished>(r.end)

            val echo =
                c.exchange(
                    request(Method.Post, "/echo", "host" to "127.0.0.1", "content-type" to "text/plain"),
                    Upload(5, 2, fieldsOf("x-request-trailer" to "t1")),
                )
            val e = withTimeout(10.seconds) { echo.done.await() }
            assertEquals("uuuuuuuuuu", e.body)
            assertEquals(mapOf("x-sum" to "10", "x-echo-trailer" to "t1"), e.trailers, "trailers both ways")

            val many = List(50) { c.exchange(get("/hello")) }
            for (m in many) {
                val x = withTimeout(10.seconds) { m.done.await() }
                assertEquals("hello", x.body, "status ${x.status}, ended ${x.end}, ${x.bodyBytes} octets, opened ${m.opened.await()}")
            }
            val last = c.close()
            assertTrue(last !is End.Broke, "closed in order: $last")

            val s = clientSettings.single()
            assertEquals(false, s.pushEnabled(), "SETTINGS_ENABLE_PUSH = 0 as the server read it")
            assertEquals((1 shl 20).toLong(), s.initialWindowSize()!!.toLong())
        }

    @Test
    fun aBodyLargerThanEveryWindowArrivesWhole() =
        runBlocking<Unit> {
            val c = Connection(port)
            val big = c.exchange(get("/big"))
            val r = withTimeout(30.seconds) { big.done.await() }
            assertEquals(BIG.toLong(), r.bodyBytes)
            assertIs<End.PeerFinished>(r.end)
            c.close()
        }

    @Test
    fun anUploadLargerThanTheServersWindowsStallsAndResumes() =
        runBlocking<Unit> {
            val c = Connection(port)
            // Netty's windows are 65535 octets: 1 MiB goes only as its WINDOW_UPDATEs arrive.
            val up = c.exchange(request(Method.Post, "/upload", "host" to "127.0.0.1"), Upload(16_384, 64))
            val r = withTimeout(30.seconds) { up.done.await() }
            assertEquals((16_384 * 64).toString(), r.body)
            c.close()
        }

    @Test
    fun theServersResetAndGoAwayArriveTyped() =
        runBlocking<Unit> {
            val c = Connection(port)
            val reset = withTimeout(10.seconds) { c.exchange(get("/reset")).done.await() }
            assertEquals(H2Code.RefusedStream, assertIs<End.PeerReset>(reset.end).code)
            // A stream the server holds open keeps the connection draining after the GOAWAY: without one, the client
            // finishes the link as soon as /goaway ends (§6.8), and a request sent then races the session's end.
            val hold = c.exchange(get("/hold"))
            val answerHold = withTimeout(10.seconds) { held.await() }
            val g = withTimeout(10.seconds) { c.exchange(get("/goaway")).done.await() }
            assertEquals("after goaway", g.body, "the stream at or below last-stream-id runs to its end")
            val late = c.exchange(get("/hello"))
            assertEquals(H2Open.Closed, withTimeout(10.seconds) { late.opened.await() }, "no new stream after GOAWAY")
            late.ended(End.WeFinished)
            answerHold()
            val h = withTimeout(10.seconds) { hold.done.await() }
            assertEquals("held", h.body, "a stream open across the GOAWAY runs to its end")
            assertIs<End.PeerFinished>(h.end)
            // The last stream ended: the client finishes the connection itself, its end the server's GOAWAY.
            val last = withTimeout(10.seconds) { c.closed.await() }.last
            assertTrue(last is End.PeerClosed && last.code == H2Code.NoError, "the session's end is the server's GOAWAY: $last")
            var refused: Failure = End.WeFinished
            c.session.reserve(Exchange(c.factory, c.session, get("/hello"), MessageContent.None), { error("full") }, { refused = it }) {
                error("reserved after the session ended")
            }
            assertEquals<Failure>(last, refused, "a request after the end is refused with that end")
        }

    @Test
    fun aCancelledTransferWhoseDataIsStillInFlightLeavesTheConnectionServing() =
        runBlocking<Unit> {
            // RFC 9113 §5.1: the server reads the RST_STREAM(CANCEL) only once it has sent a whole window of DATA after it. Those frames are
            // ignored and their flow control credited: the connection (and its window) must carry the next requests, and close in order.
            // The connection's window is a stream's here, so what comes late uses it up: one that is not credited back lets nothing more in.
            val c = Connection(port, H2Settings.Default.withConnectionWindow(H2Settings.Default.streamWindow))
            val big = c.exchange(get("/late"))
            val sendTheBody = withTimeout(10.seconds) { late.await() }
            val stream = withTimeout(10.seconds) { big.opened.await() }.fold({ it }, { error("busy") }, { error("closed") })
            val cancel =
                object : Op() {
                    override fun save(into: CallBuilder) = Unit

                    override fun run(now: Nanos) = factory(c).client.cancel(stream)

                    override fun settled(outcome: OpResult) = Unit

                    override fun ended(end: Failure) = Unit
                }
            var seq = Seq(-1)
            c.session.reserve(cancel, { error("full") }, { error("ended $it") }) { seq = it }
            check(c.session.submit(seq) == Submit.Queued)
            val r = withTimeout(10.seconds) { big.done.await() }
            assertIs<End.WeReset>(r.end)
            sendTheBody()
            repeat(8) {
                val hello = withTimeout(10.seconds) { c.exchange(get("/hello")).done.await() }
                assertEquals("hello", hello.body, "request $it after the cancel: ended ${hello.end}")
            }
            val again = withTimeout(30.seconds) { c.exchange(get("/big")).done.await() }
            assertEquals(BIG.toLong(), again.bodyBytes, "a whole transfer after the cancelled one")
            val last = c.close()
            assertTrue(last !is End.Broke, "closed in order: $last")
        }

    @Test
    fun aRequestBesideTwentyAnswersNobodyReadsIsAnsweredAndEachOfThemComesWhole() =
        runBlocking {
            val c = Connection(port)
            val reads = CompletableDeferred<Unit>()
            val paused = List(20) { c.exchange(get("/big"), reads = reads) }
            for (one in paused) withTimeout(10.seconds) { one.windowHeld.await() }
            val hello = withTimeout(10.seconds) { c.exchange(get("/hello")).done.await() }
            assertEquals("hello", hello.body, "ended ${hello.end}")
            reads.complete(Unit)
            for (one in paused) one.letGo()
            for (one in paused) assertEquals(BIG.toLong(), withTimeout(30.seconds) { one.done.await() }.bodyBytes)
            val last = c.close()
            assertTrue(last !is End.Broke, "closed in order: $last")
        }

    private fun factory(c: Connection) = c.factory

    private companion object {
        const val BIG = 4 shl 20
    }
}

// A constant body offered as owned segments; a full outlet hands them back, and they are closed.
private fun ContentOutlet.offer(body: ConstantBody): Boolean {
    val segments = body.segments()
    if (piece(segments) == Put.Taken) return true
    segments.close()
    return false
}
