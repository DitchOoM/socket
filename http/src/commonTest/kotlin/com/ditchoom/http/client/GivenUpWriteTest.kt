@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Versions
import com.ditchoom.http.h2.client.Http2Options
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.h2.server.serveHttp2
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.serving.withDispatcher
import com.ditchoom.io.ByteLink
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.LetGo
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.io.drive
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.Transport
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A write whose bytes the link still has when it gives up (its bound passed, or its caller was cancelled) gives the buffer back only once
 * nothing can read it any more, and at once: what its owner puts into it next never goes out, whenever the link goes on. The connection and
 * its other streams go on.
 */
class GivenUpWriteTest {
    /** How a write gives up. */
    private enum class GivesUp { AtItsBound, Cancelled }

    /** Whose bytes, and how they reach the link: [run] ends when the writer has its buffer back, and [writes] lends it. */
    private class Row(
        val name: String,
        /** Whether the peer says how much it takes. */
        val hasWindows: Boolean = true,
        val run: suspend TestScope.(Transport, HeldLink, writes: suspend (ByteOut) -> Unit) -> Unit,
    )

    private val rows =
        listOf(
            Row("an HTTP/2 server's answer") { transport, link, writes ->
                val options = HttpServerOptions.Default.withDispatcher(lane())
                val done = CompletableDeferred<Unit>()
                link.says(PREFACE.encodeToByteArray() + link.greeting + frame(HEADERS, END_HEADERS or END_STREAM, 1, REQUEST))
                backgroundScope.launch {
                    owner().serveHttp2(transport, options) {
                        respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) {
                            writes(this)
                            done.complete(Unit)
                        }
                    }
                }
                done.await()
            },
            Row("the content of a request on an HTTP/2 connection") { transport, link, writes ->
                link.says(link.greeting)
                val connection =
                    owner()
                        .connectHttp2(transport, Origin.Http("a", 80), Http2Options.Default.withDispatcher(lane()))
                        .fold({ it }, { error("$it") })
                val head = RequestHead(Method.Post, RequestTarget("/"), HttpVersion.Http2, FieldList(BufferFactory.managed()))
                connection.exchange(head) { writes(body) }.fold({ }, { })
            },
            Row("the content of a call over HTTP/2") { transport, link, writes ->
                link.says(link.greeting)
                call(transport, HttpVersion.Http2, writes)
            },
            Row(
                "the content of a call over HTTP/1.1",
                hasWindows = false,
            ) { transport, _, writes -> call(transport, HttpVersion.Http11, writes) },
        )

    private suspend fun TestScope.call(
        transport: Transport,
        version: HttpVersion,
        writes: suspend (ByteOut) -> Unit,
    ) {
        val settings = HttpSettings.Default.withDispatcher(lane()).withVersions(Versions.Only(version))
        val http = owner().httpClientOver(TransportDials(transport), settings)
        val content = HttpContent.streamed("text/plain", TransferTotal.Unknown) { writes(this) }
        http.send(HttpRequest.of(Method.Post, "http://a/").withContent(content)) { }.let { }
    }

    @Test
    fun aLinkThatTakesNothingMoreReadsNothingOfABufferThatIsItsOwnersAgain() = rowsOver { HeldLink(greeting = wideOpen()) }

    /** The peer reads on, but gives no window for more: what waits is the machine's to give back, and none of it is on its way to the link. */
    @Test
    fun aPeerThatGivesNoMoreWindowReadsNothingOfABufferThatIsItsOwnersAgain() =
        rowsOver(rows.filter { it.hasWindows }) { HeldLink(Int.MAX_VALUE, plainGreeting()) }

    /** The fourth piece is one byte more than the window: a part of the buffer is with the link, which takes nothing more, and a byte with the machine. */
    @Test
    fun aPieceTheWindowSplitIsLetGoOfWhole() =
        rowsOver(rows.filter { it.hasWindows }) { HeldLink(3 * PIECE + A_FEW_FRAMES, plainGreeting()) }

    private fun rowsOver(
        rows: List<Row> = this.rows,
        makeLink: () -> HeldLink,
    ) = runTest {
        for (row in rows) {
            for (how in GivesUp.entries) {
                val link = makeLink()
                var took = Duration.ZERO
                row.run(this, HeldTransport(link, testScheduler.virtualClocks().monotonic), link) { out ->
                    took =
                        lendsUntilOneGivesUp(out, how)
                }
                link.goesOn()
                advanceTimeBy(1.seconds)
                runCurrent()
                assertEquals(
                    0,
                    link.longestRunOf(AFTERWARDS),
                    "${row.name}, $how: bytes put into the buffer after it came back went out",
                )
                assertEquals(BOUND, took, "${row.name}, $how: the buffer came back so long after the write, whatever the peer does")
            }
        }
    }

    /**
     * The memory it costs is that of what was lent, whatever else the connection has queued: the pieces of the streams that gave up, and the
     * rest of the one write call under way.
     */
    @Test
    fun manyStreamsThatGiveUpAtOnceAreCopiedOnceEach() =
        runTest {
            val memory = CountsAllocated()
            val link = HeldLink()
            val transport = HeldTransport(link, testScheduler.virtualClocks().monotonic, memory)
            val options = HttpServerOptions.Default.withDispatcher(lane())
            val writing = CompletableDeferred<Unit>()
            val back = CompletableDeferred<Unit>()
            var lent = 0
            var returned = 0
            link.says(PREFACE.encodeToByteArray() + wideOpen())
            repeat(STREAMS) { link.says(frame(HEADERS, END_HEADERS or END_STREAM, 2 * it + 1, REQUEST)) }
            backgroundScope.launch {
                owner().serveHttp2(transport, options) {
                    respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) {
                        val bytes = BufferFactory.managed().allocate(PIECE.bytes)
                        bytes.fillWith(WRITTEN)
                        if (++lent == STREAMS) writing.complete(Unit)
                        while (write(bytes, Deadline.Within(BOUND)).fold({ true }, { false })) bytes.position(0)
                        bytes.fillWith(AFTERWARDS)
                        if (++returned == STREAMS) back.complete(Unit)
                    }
                }
            }
            writing.await()
            runCurrent()
            val before = memory.allocated
            back.await()
            val copied = memory.allocated - before
            assertTrue(
                copied in 1..STREAMS * PIECE + Portion.MOST_BYTES,
                "$STREAMS streams of $PIECE bytes gave up, and $copied bytes were copied",
            )
            link.goesOn()
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(0, link.longestRunOf(AFTERWARDS), "bytes put into the buffers after they came back went out")
        }

    /** Lends one buffer again and again until a write gives up; then the buffer is this test's, which writes over it. Answers how long the last took. */
    private suspend fun TestScope.lendsUntilOneGivesUp(
        out: ByteOut,
        how: GivesUp,
    ): Duration {
        val bytes = BufferFactory.managed().allocate(PIECE.bytes)
        bytes.fillWith(WRITTEN)
        while (true) {
            val began = currentTime
            bytes.position(0)
            bytes.setLimit(PIECE)
            val went =
                when (how) {
                    GivesUp.AtItsBound -> out.write(bytes, Deadline.Within(BOUND)).fold({ true }, { false })
                    GivesUp.Cancelled ->
                        withTimeoutOrNull(BOUND) { out.write(bytes, Deadline.UntilClosed).fold({ true }, { false }) } ==
                            true
                }
            if (went) continue
            bytes.fillWith(AFTERWARDS)
            return (currentTime - began).milliseconds
        }
    }

    private fun PlatformBuffer.fillWith(byte: Byte) {
        resetForWrite()
        repeat(PIECE) { writeByte(byte) }
        resetForRead()
    }

    private fun TestScope.lane(): CoroutineDispatcher = StandardTestDispatcher(testScheduler)

    private fun TestScope.owner() = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.withWorkers(lane()))

    private companion object {
        const val PIECE = 16 * 1024
        const val STREAMS = 50

        /** More than the heads and frame headers around three pieces take, and less than a piece. */
        const val A_FEW_FRAMES = 1000
        val BOUND = 1.seconds

        const val WRITTEN = 0x61.toByte()
        const val AFTERWARDS = 0x5A.toByte()

        const val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"

        // RFC 7541 appendix A: `:method GET`, `:scheme http`, `:path /`; then `:authority: a`, a literal that is not indexed.
        val REQUEST = byteArrayOf(0x82.toByte(), 0x86.toByte(), 0x84.toByte(), 0x01, 0x01, 0x61)
        const val HEADERS = 1
        const val SETTINGS = 4
        const val WINDOW_UPDATE = 8
        const val ACK = 1
        const val END_STREAM = 1
        const val END_HEADERS = 4

        /** SETTINGS with the largest stream window, their acknowledgement, and as large a window of the connection: only the link holds a writer back. */
        fun wideOpen(): ByteArray =
            frame(SETTINGS, 0, 0, byteArrayOf(0, 4) + int32(Int.MAX_VALUE)) + frame(SETTINGS, ACK, 0) +
                frame(WINDOW_UPDATE, 0, 0, int32(Int.MAX_VALUE - 65_535))

        /** SETTINGS that change nothing, and their acknowledgement: 65,535 bytes for a stream, and for all of them. */
        fun plainGreeting(): ByteArray = frame(SETTINGS, 0, 0) + frame(SETTINGS, ACK, 0)

        fun int32(value: Int) = ByteArray(4) { (value ushr (24 - 8 * it)).toByte() }

        fun frame(
            type: Int,
            flags: Int,
            stream: Int,
            payload: ByteArray = ByteArray(0),
        ): ByteArray =
            byteArrayOf(
                (payload.size ushr 16).toByte(),
                (payload.size ushr 8).toByte(),
                payload.size.toByte(),
                type.toByte(),
                flags.toByte(),
            ) +
                int32(stream) + payload
    }
}

/**
 * A link that takes [takes] bytes and then nothing, until it [goesOn] or ends. It reads the bytes of a write when it takes them, as a socket
 * whose peer reads again does: what it [got] is what the memory held then.
 */
private class HeldLink(
    private val takes: Int = ROOM,
    /** What the peer says first. */
    val greeting: ByteArray = ByteArray(0),
) : ByteLink {
    private val arrivals = Channel<ByteArray>(Channel.UNLIMITED)
    private val room = CompletableDeferred<Boolean>()
    private val got = ArrayList<Byte>()
    private var given = 0

    fun says(bytes: ByteArray) = arrivals.trySend(bytes).let { }

    /** The peer reads again. */
    fun goesOn() = room.complete(true).let { }

    fun longestRunOf(byte: Byte): Int {
        var longest = 0
        var run = 0
        for (b in got) {
            run = if (b == byte) run + 1 else 0
            longest = maxOf(longest, run)
        }
        return if (longest > A_FEW) longest else 0
    }

    override val info: LinkInfo get() = LinkInfo.ByteStream

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        val bytes = arrivals.receiveCatching().getOrNull() ?: return to.ended(End.WeClosed(EndCode.None))
        for (b in bytes) into.writeByte(b)
        to.bytes(bytes.size)
    }

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) {
        given += portion.size
        if (given > takes && !room.await()) return to.ended(End.WeClosed(EndCode.None))
        while (portion.begin()) {
            val s = portion.current
            while (s.hasRemaining()) got.add(s.readByte())
            portion.rest()
        }
        to.written()
    }

    override suspend fun letGo(portion: Portion): LetGo {
        portion.letGo()
        return LetGo.Now
    }

    override suspend fun finish(to: LinkWrites) = to.written()

    override fun stop(code: EndCode) = Unit

    override suspend fun abort(code: EndCode) = close()

    override suspend fun close() {
        room.complete(false)
        arrivals.close()
    }

    private companion object {
        const val ROOM = 60_000

        /** So many equal bytes in a row are no frame head or field. */
        const val A_FEW = 32
    }
}

/** What was asked of it, in all. */
private class CountsAllocated : BufferFactory by BufferFactory.managed() {
    var allocated = 0
        private set

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        allocated += size.inWholeBytes.toInt()
        return BufferFactory.managed().allocate(size, byteOrder)
    }
}

/** Runs the session on [link], with the library's own pump. */
private class HeldTransport(
    private val link: HeldLink,
    override val clock: Clock,
    override val memory: BufferFactory = BufferFactory.managed(),
) : Transport {
    override suspend fun run(session: Driven): Failure = drive(link, session, clock, Limits.Default, (16 * 1024).bytes, memory)
}
