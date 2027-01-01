@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerRequest
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.serving.Http2ServerOptions
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.read
import com.ditchoom.io.readAll
import com.ditchoom.io.readEach
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.PieceKind
import com.ditchoom.io.testkit.wait.Progress
import com.ditchoom.io.testkit.wait.Reads
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.Tie
import com.ditchoom.io.testkit.wait.TimedPiece
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testkit.ownerOnTheTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun bufferOf(bytes: List<Int>): ReadBuffer {
    val b = BufferFactory.managed().allocate(bytes.size.bytes)
    for (byte in bytes) b.writeByte(byte.toByte())
    b.resetForRead()
    return b
}

/** The content of a request on an HTTP/2 server, read by its handler: DATA frames of stream 1. */
internal abstract class H2ServerContent : WaitSubject {
    override val rule: WaitRule = WaitRule.OneEndInAll
    override val tie = Tie.DeadlineFirst
    override val readsStop =
        ReadsStop.Cannot(
            "a handler's read waits by its own deadline in a coroutine (the machine's own head wait is the one ServerAbuseTest holds while reads stop)",
        )
    override val wire =
        WaitWire(
            answer = listOf(0, 0, 1, 0, 0, 0, 0, 0, 1, 'a'.code),
            content = listOf('a'.code),
            contentFrom = 9,
            nothing =
                mapOf(
                    "empty DATA frame" to listOf(0, 0, 0, 0, 0, 0, 0, 0, 1),
                    "PING" to listOf(0, 0, 8, 6, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8),
                    "unknown frame" to listOf(0, 0, 0, 0xFA, 0, 0, 0, 0, 1),
                ),
        )

    /** The handler's read of the first bytes of [body], told [deadline]. */
    abstract suspend fun content(
        body: ReceiveStream,
        deadline: Duration,
    ): Outcome<List<Int>, Failure>

    // No idle watch: it sleeps on the workers, whose time is the machine's, and its timer would keep Node from ending.
    open val waits: ServerWaits = ServerWaits.Default.withIdle(Deadline.UntilClosed)

    private val options: Http2ServerOptions
        get() = HttpServerOptions.Default.withWaits(waits).withDispatcher(Dispatchers.Unconfined)

    override fun TestScope.open(script: PeerScript): WaitReader {
        val scope = this
        val net = VirtualTransport(VirtualClock())
        // The link's own timers stand still (nothing here waits for them); what a handler waits with is the test's time.
        val timed =
            object : Transport by net {
                override val clock: Clock = handClock()
            }
        val asked = CompletableDeferred<ServerRequest>()
        val owner = ownerOnTheTest()
        backgroundScope.launch(Dispatchers.Unconfined) {
            owner.serveHttp2(
                timed,
                options,
            ) {
                asked.complete(request)
                try {
                    awaitCancellation()
                } finally {
                    respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty))
                }
            }
        }
        val link = net.open()
        val peer = Http2ClientPeer(link)
        peer.hello()
        peer.request(1, "POST")
        script.playInto(scope) {
            link.feed(bufferOf(it))
            link.flush()
        }
        return WaitReader { deadline ->
            content(asked.await().body, deadline).fold(
                { WaitAnswer.Answered(it) },
                { if (it is DeadlinePassed || it === LinkFailures.idle) WaitAnswer.Passed else WaitAnswer.Ended("$it") },
            )
        }
    }
}

internal object H2ServerContentWait : H2ServerContent() {
    override val name = "HTTP/2 server, request content"
    override val documented = Documented.Stated("Deadline.Within (io)", "Each call waits at most [duration], in all")

    override suspend fun content(
        body: ReceiveStream,
        deadline: Duration,
    ) = body.read(Deadline.Within(deadline)) { bytes() }
}

class H2ServerContentWaitTests : WaitSuite(H2ServerContentWait)

/** A handler on a server that was told nothing: the server's own wait is the end of every way to read. */
internal abstract class H2ServerUnsetContent(
    way: String,
) : H2ServerContent() {
    override val rule: WaitRule = WaitRule.SinceProgress(setOf(Progress.Content))
    override val name = "HTTP/2 server, request content, the default, $way"
    override val documented =
        Documented.Stated(
            "ServerWaits.content",
            "How long a request's content may go without a byte arriving while it is owed",
        )
    override val deadline = 60.seconds
    override val reads = Reads.OnePerConnection
}

private fun Lent.bytes(): List<Int> = List(remaining) { readByte().toInt() }

class H2ServerUnsetContentWaitTests :
    WaitSuite(
        object : H2ServerUnsetContent("read") {
            override suspend fun content(
                body: ReceiveStream,
                deadline: Duration,
            ) = body.read { bytes() }
        },
    )

class H2ServerUnsetReadUntilClosedWaitTests :
    WaitSuite(
        object : H2ServerUnsetContent("read(UntilClosed)") {
            override suspend fun content(
                body: ReceiveStream,
                deadline: Duration,
            ) = body.read(Deadline.UntilClosed) { bytes() }
        },
    )

class H2ServerUnsetLongerPolicyWaitTests :
    WaitSuite(
        object : H2ServerUnsetContent("read(Within an hour)") {
            override suspend fun content(
                body: ReceiveStream,
                deadline: Duration,
            ) = body.read(Deadline.Within(1.hours)) { bytes() }
        },
    )

class H2ServerUnsetReadEachWaitTests :
    WaitSuite(
        object : H2ServerUnsetContent("readEach") {
            override suspend fun content(
                body: ReceiveStream,
                deadline: Duration,
            ): Outcome<List<Int>, Failure> = Outcome.failed(body.readEach { return Outcome.ok(bytes()) })
        },
    )

/** One byte as a frame of its own. */
private object OneByte : Decoder<Int>, FrameDetector {
    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize = if (stream.available() - baseOffset < 1) FrameSize.NeedsMoreData else FrameSize.declared(1, 0)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Int = buffer.readByte().toInt()
}

class H2ServerUnsetCodecWaitTests :
    WaitSuite(
        object : H2ServerUnsetContent("a codec's readEach") {
            override suspend fun content(
                body: ReceiveStream,
                deadline: Duration,
            ): Outcome<List<Int>, Failure> = Outcome.failed(body.readEach(OneByte) { return Outcome.ok(listOf(it)) })
        },
    )

/** Reading everything waits for each piece as a read does, and for the end after the last one. */
class H2ServerWholeContentWaitTests {
    private suspend fun TestScope.whole(
        content: Deadline,
        vararg script: TimedPiece,
    ): Pair<Outcome<Long, Failure>, Duration> {
        val rig =
            object : H2ServerContent() {
                override val name = "HTTP/2 server, all of the content"
                override val documented = Documented.Stated("ServerWaits.content", "without a byte arriving")
                override val waits = super.waits.withContent(content)
                var answer: Outcome<Long, Failure> = Outcome.failed(LinkFailures.lost)

                override suspend fun content(
                    body: ReceiveStream,
                    deadline: Duration,
                ): Outcome<List<Int>, Failure> {
                    answer = body.readAll(1.KiB) { it.size.inWholeBytes }
                    return Outcome.ok(emptyList())
                }
            }
        val reader = with(rig) { open(PeerScript(script.toList())) }
        val began = testScheduler.currentTime
        reader.read(1.seconds).let { }
        return rig.answer to (testScheduler.currentTime - began).milliseconds
    }

    private fun piece(
        at: Duration,
        last: Boolean = false,
    ) = TimedPiece(at, listOf(0, 0, 1, 0, if (last) 1 else 0, 0, 0, 0, 1, 'a'.code), PieceKind.Content)

    @Test
    fun allOfTheContentIsReadAsLongAsItKeepsComing() =
        runTest {
            val (got, at) =
                whole(
                    ServerWaits.Default.content,
                    piece(50.seconds),
                    piece(100.seconds),
                    piece(150.seconds, last = true),
                )
            assertEquals(3L, got.fold({ it }, { error("$it") }))
            assertEquals(150.seconds, at)
        }

    @Test
    fun contentThatStopsEndsTheReadOfAllOfItAfterTheServersWait() =
        runTest {
            val (got, at) = whole(ServerWaits.Default.content, piece(10.seconds))
            assertSame(LinkFailures.idle, got.fold({ error("a part told as all") }, { it }))
            assertEquals(70.seconds, at)
        }

    @Test
    fun aServerToldToWaitUntilClosedWaits() =
        runTest {
            val (got, at) = whole(Deadline.UntilClosed, piece(10.seconds), piece(2.hours, last = true))
            assertEquals(2L, got.fold({ it }, { error("$it") }))
            assertEquals(2.hours, at)
        }
}
